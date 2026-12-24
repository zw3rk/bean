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
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Byte-exact pins for the W42 query goldens vendored from cardano-ledger {@code 9df9f98c} {@code
 * libs/cardano-ledger-api/golden/dijkstra/cbor/}. Each file is {@code serialize} of a list of
 * {@code EncCBOR} examples ({@code cborGoldenSpec} / {@code goldenForEncCBOR}). The W36 encoders
 * for pool state and stake snapshots are not modified; this class calls them.
 */
final class W42QueryGoldenTest {

  private static final HexFormat HEX = HexFormat.of();

  /** (+) Committee examples round-trip through the typed codec, including the empty answer. */
  @Test
  void committeeExamplesRoundTrip() throws IOException {
    List<byte[]> examples = examples("queryLeiosCommittee.cbor");
    assertEquals(3, examples.size());
    assertArrayEquals(W42StakingQueries.EMPTY_COMMITTEE, examples.get(0));
    for (byte[] example : examples) {
      byte[] again =
          W42StakingQueries.encodeCommittee(
              W42StakingQueries.decodeCommittee(example), com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
      assertSameBytes(example, again);
    }
  }

  /** (+) The 14-field stake-pool-state map round-trips, nulls included. */
  @Test
  void stakePoolStateExamplesRoundTrip() throws IOException {
    List<byte[]> examples = examples("queryStakePoolState.cbor");
    assertEquals(3, examples.size());
    assertArrayEquals(new byte[] {(byte) 0xa0}, examples.get(0));
    for (byte[] example : examples) {
      byte[] again =
          W42StakingQueries.encodeStakePoolState(W42StakingQueries.decodeStakePoolState(example));
      assertSameBytes(example, again);
    }
  }

  /**
   * (+) {@code StakeSnapshots} is still four fields at {@code 9df9f98c} ({@code Query.hs:713}). The
   * existing encoder reproduces both examples, including the non-zero empty totals.
   */
  @Test
  void stakeSnapshotExamplesMatchTheExistingEncoder() throws IOException {
    List<byte[]> examples = examples("queryStakeSnapshots.cbor");
    assertEquals(2, examples.size());
    for (byte[] example : examples) {
      assertSameBytes(example, encodeSnapshots(example));
    }
  }

  /**
   * (+) {@code QueryPoolStateResult} stays four maps. The empty example is the existing encoder's
   * empty answer. The populated example is rebuilt through that encoder, relays and metadata held
   * raw, so a stock re-encode has to keep the {@code 9df9f98c} bytes (IPv4 {@code 7f000001}).
   */
  @Test
  void poolStateExamplesMatchTheExistingEncoder() throws IOException {
    List<byte[]> examples = examples("queryPoolState.cbor");
    assertEquals(2, examples.size());
    assertSameBytes(
        examples.get(0), StakingQueryCodec.encodePoolState(List.of(), Map.of(), Map.of()));
    assertSameBytes(examples.get(1), encodePoolState(examples.get(1)));
  }

  private static byte[] encodeSnapshots(byte[] example) {
    CborReader r = reader(example);
    long n = r.readArrayHeader();
    if (n != 4) {
      fail("StakeSnapshots length " + n);
    }
    Map<byte[], long[]> pools = new LinkedHashMap<>();
    long pairs = r.readMapHeader();
    boolean indefinite = pairs < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < pairs; i++) {
      byte[] id = bytes(r.readByteString());
      if (r.readArrayHeader() != 3) {
        fail("stake triple");
      }
      pools.put(
          id,
          new long[] {
            r.readBigInteger().longValueExact(),
            r.readBigInteger().longValueExact(),
            r.readBigInteger().longValueExact()
          });
    }
    long mark = r.readBigInteger().longValueExact();
    long set = r.readBigInteger().longValueExact();
    long go = r.readBigInteger().longValueExact();
    return StakingQueryCodec.encodeStakeSnapshots(pools, mark, set, go);
  }

  private static byte[] encodePoolState(byte[] example) {
    CborReader r = reader(example);
    if (r.readArrayHeader() != 4) {
      fail("QueryPoolStateResult length");
    }
    List<StakingQueryCodec.StakePoolParam> registered = readPoolMap(r);
    List<StakingQueryCodec.StakePoolParam> future = readPoolMap(r);
    Map<byte[], Long> retiring = readLongMap(r);
    Map<byte[], Long> deposits = readLongMap(r);
    return StakingQueryCodec.encodePoolState(registered, future, retiring, deposits);
  }

  private static List<StakingQueryCodec.StakePoolParam> readPoolMap(CborReader r) {
    List<StakingQueryCodec.StakePoolParam> pools = new ArrayList<>();
    long pairs = r.readMapHeader();
    boolean indefinite = pairs < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < pairs; i++) {
      r.readByteString(); // map key; the value carries the same pool id
      pools.add(readPool(r));
    }
    return pools;
  }

  private static StakingQueryCodec.StakePoolParam readPool(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 9) {
      fail("this golden's StakePoolParams has no leios key, length " + n);
    }
    byte[] poolId = bytes(r.readByteString());
    byte[] vrf = bytes(r.readByteString());
    long pledge = r.readBigInteger().longValueExact();
    long cost = r.readBigInteger().longValueExact();
    if (r.readTag() != 30 || r.readArrayHeader() != 2) {
      fail("margin");
    }
    Ratio margin = new Ratio(r.readBigInteger(), r.readBigInteger());
    byte[] account = bytes(r.readByteString());
    int header = account[0] & 0xff;
    Credential reward =
        new Credential((header & 0x10) != 0, Arrays.copyOfRange(account, 1, account.length));
    if (r.readTag() != 258) {
      fail("owners set tag");
    }
    List<Credential> owners = new ArrayList<>();
    long ownersN = r.readArrayHeader();
    for (long i = 0; i < ownersN; i++) {
      owners.add(Credential.keyHash(bytes(r.readByteString())));
    }
    byte[] rawRelays = bytes(r.readRawItem());
    byte[] rawMetadata = bytes(r.readRawItem());
    PoolParameters params =
        new PoolParameters(
            pledge,
            cost,
            margin,
            reward,
            owners,
            List.of(),
            Optional.of(rawRelays),
            Optional.of(rawMetadata),
            Optional.empty());
    return new StakingQueryCodec.StakePoolParam(poolId, vrf, params, header & 0x0f);
  }

  private static Map<byte[], Long> readLongMap(CborReader r) {
    Map<byte[], Long> map = new LinkedHashMap<>();
    long pairs = r.readMapHeader();
    boolean indefinite = pairs < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < pairs; i++) {
      map.put(bytes(r.readByteString()), r.readBigInteger().longValueExact());
    }
    return map;
  }

  private static List<byte[]> examples(String name) throws IOException {
    byte[] file;
    try (InputStream in = W42QueryGoldenTest.class.getResourceAsStream("/w42/" + name)) {
      if (in == null) {
        fail("missing resource w42/" + name);
      }
      file = in.readAllBytes();
    }
    CborReader r = reader(file);
    long n = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      out.add(bytes(r.readRawItem()));
    }
    return out;
  }

  private static CborReader reader(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor));
  }

  private static byte[] bytes(MemorySegment segment) {
    return CborSegments.bytes(segment);
  }

  private static void assertSameBytes(byte[] expected, byte[] actual) {
    if (Arrays.equals(expected, actual)) {
      return;
    }
    int n = Math.min(expected.length, actual.length);
    int at = 0;
    while (at < n && expected[at] == actual[at]) {
      at++;
    }
    fail(
        "length "
            + expected.length
            + " vs "
            + actual.length
            + " at "
            + at
            + " expected "
            + window(expected, at)
            + " actual "
            + window(actual, at));
  }

  private static String window(byte[] bytes, int at) {
    if (bytes.length == 0) {
      return "empty";
    }
    int from = Math.max(0, at - 8);
    int to = Math.min(bytes.length, at + 8);
    return HEX.formatHex(Arrays.copyOfRange(bytes, from, to));
  }
}
