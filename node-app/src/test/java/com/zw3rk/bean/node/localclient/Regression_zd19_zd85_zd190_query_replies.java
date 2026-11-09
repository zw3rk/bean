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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD19 (GetCBOR empty replies use the same tag-24 framing as populated ones), ZD85 (an indefinite
 * pool-metadata spelling the ledger admits is readable) and ZD190 (an unseeded pool deposit is
 * never reported as 2^64-1).
 */
final class Regression_zd19_zd85_zd190_query_replies {

  private static final byte[] NOTHING = new byte[] {(byte) 0xf6};
  private static final byte[] POOL = filled(28, 0x07);

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  // ZD19

  @Test
  void anEmptyPoolStateReplyIsTheSameTag24FramingAsAPopulatedOne() {
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, new NodeQueryState() {});
    byte[] out = d.answer(HexFormat.of().parseHex("82008200820682098213f6"));
    // [1, #6.24(bstr .cbor [{},{},{},{}])]
    assertArrayEquals(HexFormat.of().parseHex("81d8184584a0a0a0a0"), out);
  }

  @Test
  void anEmptyStakeSnapshotsReplyIsTag24Too() {
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, new NodeQueryState() {});
    byte[] out = d.answer(HexFormat.of().parseHex("82008200820682098214f6"));
    assertArrayEquals(HexFormat.of().parseHex("81d8184584a0000000"), out);
  }

  // ZD85

  @Test
  void anIndefiniteMetadataArrayReadsAndReEncodesDefinite() {
    byte[] hash = filled(32, 0x11);
    byte[] indefinite =
        new CborWriter()
            .beginIndefiniteArray()
            .writeText("https://pool.example/meta.json")
            .writeBytes(hash)
            .writeBreak()
            .toByteArray();
    List<W42StakingQueries.StakePoolRow> rows = rows(withMetadata(indefinite), 0L);
    assertNotNull(rows);
    W42StakingQueries.PoolMetadata md = rows.get(0).state().metadata();
    assertEquals("https://pool.example/meta.json", md.url());
    assertArrayEquals(hash, md.hash());
  }

  // ZD190

  @Test
  void anUnseededDepositFallsBackToThePoolDepositParameter() {
    List<W42StakingQueries.StakePoolRow> rows = rows(withMetadata(null), 500_000_000L);
    assertEquals(BigInteger.valueOf(500_000_000L), rows.get(0).state().deposit());
  }

  @Test
  void anUnseededDepositWithNoFallbackIsNeverTwoToTheSixtyFourMinusOne() {
    BigInteger deposit = rows(withMetadata(null), 0L).get(0).state().deposit();
    assertEquals(BigInteger.ZERO, deposit);
  }

  @Test
  void aRecordedDepositWinsOverTheFallback() {
    assertEquals(2_000_000L, W42LedgerQueries.depositOrFallback(2_000_000L, 500_000_000L));
    assertEquals(0L, W42LedgerQueries.depositOrFallback(0L, 500_000_000L));
    assertEquals(500_000_000L, W42LedgerQueries.depositOrFallback(-1L, 500_000_000L));
  }

  private static PoolParameters withMetadata(byte[] rawMetadata) {
    PoolParameters base =
        new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x55)), List.of());
    return rawMetadata == null
        ? base
        : base.withRawWire(Optional.empty(), Optional.of(rawMetadata));
  }

  private static List<W42StakingQueries.StakePoolRow> rows(PoolParameters params, long fallback) {
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 10L);
    ledger.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0x99), params)),
            List.of()));
    return W42LedgerQueries.stakePoolRows(ledger, NOTHING, false, 1, fallback);
  }
}
