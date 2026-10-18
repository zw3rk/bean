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
 * W42-DEV-5 — {@code GetStakeDistribution2} (tag 37) against cardano-ledger {@code 9df9f98c}.
 *
 * <p>The vendored golden is {@code libs/cardano-ledger-api/golden/dijkstra/cbor/
 * querySetSnapshotStakePoolDistr.cbor}. Its first example is {@code def}: an empty {@code
 * PoolDistr} whose {@code pdTotalActiveStake} is {@code knownNonZeroCoin @1} ({@code 82 a0 01}).
 * Encoding that total as {@code 0} is what {@code dijkstra query stake-distribution} rejects with
 * {@code DeserialiseFailure "Encountered zero while trying to construct a NonZero value"}. A
 * present BLS key is the golden's {@code 81 <> BlsKey} wrap ({@code PoolDistr.hs} {@code SJust}).
 * A keyless pool is four fields ending in {@code 80} ({@code StrictMaybe} {@code SNothing} as an
 * empty list). The file contains no 3-field pool.
 */
final class W42Dev5StakeDistributionGoldenTest {

  private static final long SUPPLY = 45_000_000_000_000_000L;

  @Test
  void emptyPoolDistrMatchesThe9df9f98cDefault() throws IOException {
    byte[] golden = golden();
    // Outer array of examples, then the first PoolDistr: 82 a0 01.
    assertEquals(0x83, golden[0] & 0xff);
    assertArrayEquals(
        Arrays.copyOfRange(golden, 1, 4),
        StakingQueryCodec.encodePoolDistr(List.of(), SUPPLY, true));
  }

  @Test
  void dijkstraKeyCarriesTheGoldenStrictMaybeWrap() throws IOException {
    byte[] golden = golden();
    byte[] marker = new byte[] {(byte) 0x81, (byte) 0x82, (byte) 0x58, (byte) 0x60};
    int at = indexOf(golden, marker);
    assertTrue(at >= 0, "golden contains an SJust BlsKey");
    // SJust wrap is 150 bytes: 81 + 82 + 58 60 + 96 + 58 30 + 48.
    byte[] wrap = Arrays.copyOfRange(golden, at, at + 150);
    byte[] rawKey = Arrays.copyOfRange(wrap, 1, wrap.length);

    byte[] out =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    h28(0x07), 100, h32(0x99), Optional.of(rawKey))),
            1000,
            true);
    assertTrue(indexOf(out, wrap) >= 0, "encoded 4th field is the golden SJust wrap");

    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readMapHeader());
    r.readByteString();
    assertEquals(4, r.readArrayHeader(), "SJust BlsKey makes a 4-field IndividualPoolStake");
  }

  /**
   * Golden example two (bytes 4 through 78) is one keyless pool: stake 1, ratio 1/1, and a trailing
   * {@code 80}. The other keyless entry (bytes 340 through 385) is stake 1000000000 and ratio 1/4,
   * also ending in {@code 80}. Example three's map is not one circulation, so only that entry is
   * reproduced.
   */
  @Test
  void dijkstraKeylessPoolsMatchTheGoldenEmptyList() throws IOException {
    byte[] golden = golden();
    int threeField = 0;
    for (byte value : golden) {
      if (value == (byte) 0x83) {
        threeField++;
      }
    }
    assertEquals(1, threeField, "the only 0x83 is the outer example array");

    byte[] example = Arrays.copyOfRange(golden, 4, 79);
    assertEquals(0x84, example[32] & 0xff);
    assertEquals(0x80, example[73] & 0xff);
    byte[] out =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    Arrays.copyOfRange(example, 4, 32), 1L, Arrays.copyOfRange(example, 41, 73))),
            1L,
            true);
    assertArrayEquals(example, out);

    byte[] entry = Arrays.copyOfRange(golden, 340, 386);
    assertEquals(0x84, entry[0] & 0xff);
    assertEquals(0x80, entry[45] & 0xff);
    byte[] fraction =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    Arrays.copyOfRange(golden, 312, 340),
                    1_000_000_000L,
                    Arrays.copyOfRange(entry, 13, 45))),
            4_000_000_000L,
            true);
    assertArrayEquals(entry, Arrays.copyOfRange(fraction, 32, fraction.length - 5));
  }

  @Test
  void fromGenesisQueryStateServesTheLiveFraction() {
    LedgerState ls = new LedgerState();
    PoolParameters params =
        new PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h28(0x55)),
                List.of(Credential.keyHash(h28(0xaa))),
                List.of(new Relay.Host("relay.bean", 3001)))
            .withLeiosKey(Optional.of(rawKeyFromGolden()));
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

  private static byte[] rawKeyFromGolden() {
    try {
      byte[] golden = golden();
      byte[] marker = new byte[] {(byte) 0x81, (byte) 0x82, (byte) 0x58, (byte) 0x60};
      int at = indexOf(golden, marker);
      return Arrays.copyOfRange(golden, at + 1, at + 150);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] golden() throws IOException {
    try (InputStream in =
        W42Dev5StakeDistributionGoldenTest.class.getResourceAsStream(
            "/w42/9df9f98c-querySetSnapshotStakePoolDistr.cbor")) {
      assertNotNull(in, "vendored 9df9f98c golden");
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
