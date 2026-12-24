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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-5 — {@code GetStakeDistribution2} (tag 37) is core {@code PoolDistr}.
 *
 * <p>The oracle is ouroboros-consensus {@code 840e789b}
 * {@code Result_Dijkstra_StakeDistribution2} (byte-identical at {@code 7db3f7c0}). Its leading
 * {@code 81} is the cardano example wrapper {@code [result]}. The {@code PoolDistr} under it is one
 * keyless pool with ratio 1/1, coin 1, total 1 — but its ROW is stale: the golden was generated
 * against the pre-gate ledger, so its row is 3 fields, while the pinned cardano-ledger {@code
 * a8202cd7f3} ({@code PoolDistr.hs:89-96}) encodes every Dijkstra row as 4 fields with {@code
 * SNothing} as {@code 80} (what the Dijkstra client decodes at version 12). This test reuses the
 * golden's pool id, VRF, and arithmetic, and pins the version-12 row shape around them.
 *
 * <p>An empty distribution's total is still {@code knownNonZeroCoin @1} ({@code 82 a0 01}). This
 * golden is populated, so that check is the literal default. Writing {@code 0} is what {@code
 * dijkstra query stake-distribution} rejects with {@code DeserialiseFailure "Encountered zero
 * while trying to construct a NonZero value"}.
 */
final class W42Dev5StakeDistributionGoldenTest {

  private static final long SUPPLY = 45_000_000_000_000_000L;

  @Test
  void emptyPoolDistrTotalIsNonZeroOne() {
    assertArrayEquals(
        new byte[] {(byte) 0x82, (byte) 0xa0, 0x01},
        StakingQueryCodec.encodePoolDistr(List.of(), SUPPLY, true));
  }

  @Test
  void keylessPoolMatchesThe840e789bResultAtVersion12() throws IOException {
    // Pool id, VRF, and 1/1 arithmetic come from the vendored 840e789b golden (still valid); the
    // row SHAPE is the pinned ledger's version-12 gate (r1: a8202cd7f3 PoolDistr.hs:89-96) — 4
    // fields with SNothing as 80 — not the golden's stale 3-field row. Red before the fix: bean
    // emits the 3-field presence-rule form.
    byte[] wrapped = golden();
    assertEquals(75, wrapped.length);
    assertEquals(0x81, wrapped[0] & 0xff, "cardano query-result wrapper [result]");
    byte[] poolDistr = Arrays.copyOfRange(wrapped, 1, wrapped.length);
    assertEquals(0x82, poolDistr[0] & 0xff);
    assertEquals(0x83, poolDistr[32] & 0xff, "the vendored golden's row is the stale 3-field form");
    assertEquals(0x01, poolDistr[38] & 0xff, "individualTotalPoolStake");
    assertEquals(0x01, poolDistr[73] & 0xff, "total is the byte after the VRF");
    byte[] poolId = Arrays.copyOfRange(poolDistr, 4, 32);
    byte[] vrf = Arrays.copyOfRange(poolDistr, 41, 73);
    byte[] out =
        StakingQueryCodec.encodePoolDistr(
            List.of(new StakingQueryCodec.IndividualPoolStake(poolId, 1L, vrf)), 1L, true);
    // Same bytes as the golden, except the row header 83 → 84 and an 80 after the VRF.
    byte[] expected = new byte[poolDistr.length + 1];
    System.arraycopy(poolDistr, 0, expected, 0, 32);
    expected[32] = (byte) 0x84;
    System.arraycopy(poolDistr, 33, expected, 33, 40);
    expected[73] = (byte) 0x80;
    expected[74] = poolDistr[73];
    assertArrayEquals(expected, out);
  }

  /**
   * {@code SJust} is not in the tag-37 golden. {@code PoolDistr.hs} wraps the raw key in
   * {@code 81}.
   */
  @Test
  void dijkstraKeyIsFourFieldsAroundTheRawKey() {
    byte[] rawKey = rawBlsKey();
    byte[] wrap = new byte[rawKey.length + 1];
    wrap[0] = (byte) 0x81;
    System.arraycopy(rawKey, 0, wrap, 1, rawKey.length);

    byte[] out =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    h28(0x07), 100, h32(0x99), Optional.of(rawKey))),
            1000,
            true);
    assertTrue(indexOf(out, wrap) >= 0, "encoded 4th field is 81 <> raw BlsKey");

    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readMapHeader());
    r.readByteString();
    assertEquals(4, r.readArrayHeader(), "SJust BlsKey makes a 4-field IndividualPoolStake");
  }

  @Test
  void fromGenesisQueryStateServesTheLiveFraction() {
    LedgerState ls = new LedgerState();
    // A W42 fold: the bare [bstr96, bstr48] key below is the pre-#6381 wire form this golden
    // pins. (An unarmed/V12_0 ledger would take the BlsKeyState form and refuse the bare key.)
    ls.setLeiosPrototype(LeiosPrototype.W42);
    PoolParameters params =
        new PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0xaa))),
                List.of(new Relay.Host("relay.bean", 3001)))
            .withLeiosKey(Optional.of(rawBlsKey()));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(h28(0x07), h32(0x99), params)),
            List.of()));
    ls.seedDelegations(Map.of(Credential.keyHash(h28(0xaa)), h28(0x07)));
    ls.seedIncrementalStakeByCredential(Map.of(Credential.keyHash(h28(0xaa)), 90L));
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 10L));
    ls.seedPots(new Pots(0L, SUPPLY - 1000L, 0L));

    ChainNodeQueryState state = new ChainNodeQueryState(origin());
    state.setMaxLovelaceSupply(SUPPLY);
    state.bindLedgerState(() -> ls);

    byte[] cbor = state.stakeDistributionCbor(true);
    assertNotNull(cbor);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readMapHeader());
    assertArrayEquals(h28(0x07), r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(4, r.readArrayHeader());
    assertEquals(30, r.readTag());
    assertEquals(2, r.readArrayHeader());
    assertEquals(1L, r.readUInt(), "100/1000 reduces to 1/10");
    assertEquals(10L, r.readUInt());
    assertEquals(100L, r.readUInt());
    r.readByteString();
    assertEquals(1, r.readArrayHeader(), "SJust");
    r.skipValue(); // BlsKey
    assertEquals(100L, r.readUInt(), "pdTotalActiveStake");
  }

  /**
   * Raw {@code BlsKey} CBOR: {@code [bstr96, bstr48]}. Not taken from the tag-36 API golden.
   */
  private static byte[] rawBlsKey() {
    byte[] raw = new byte[149];
    raw[0] = (byte) 0x82;
    raw[1] = 0x58;
    raw[2] = 0x60;
    Arrays.fill(raw, 3, 99, (byte) 0x11);
    raw[99] = 0x58;
    raw[100] = 0x30;
    Arrays.fill(raw, 101, 149, (byte) 0x22);
    return raw;
  }

  private static byte[] golden() throws IOException {
    try (InputStream in =
        W42Dev5StakeDistributionGoldenTest.class.getResourceAsStream(
            "/w42/840e789b-Result_Dijkstra_StakeDistribution2.cbor")) {
      assertNotNull(in, "vendored 840e789b Result_Dijkstra_StakeDistribution2");
      return in.readAllBytes();
    }
  }

  private static int indexOf(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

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

  private static ChainReader origin() {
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
}
