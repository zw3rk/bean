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
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * N2C39-1: {@code cardano-cli query leadership-schedule --current} (10.15.1) against bean dies
 * with {@code BearerClosed} — bean's GetCBOR switch answers inner tags 13/19/20 but not 36
 * ({@code GetPoolDistr2}), so the server closes the whole bearer instead of answering.
 *
 * <p>The command's query list (cardano-cli {@code cardano-cli-10.15.1.0:Query/Run.hs}
 * {@code runQueryLeadershipScheduleCmd}, cardano-api {@code 10.25.0.0:Query/Internal/Expr.hs} +
 * {@code Type/QueryInMode.hs}): current era (HardFork 1), protocol parameters (Shelley 3),
 * protocol state (GetCBOR inner 13), era history (HardFork 0), epoch (Shelley 1) — all served —
 * then the pool distribution ({@code QueryPoolDistribution → GetCBOR(GetPoolDistr2)}, inner 36).
 * Every one of those is a valid upstream query (ouroboros-consensus {@code 0ce94ef21} {@code
 * Shelley/Ledger/Query.hs:819-1010}: {@code (2, 36)} decodes; {@code GetCBOR} wraps the result
 * with {@code mkSerialised} at the latest version), and a stock node <em>answers</em> it
 * ({@code answerPureBlockQuery: GetPoolDistr2 → querySetSnapshotStakePoolDistr}). Closing the
 * bearer is what upstream does only for a query its codec <em>rejects</em> (unknown tag, bad
 * arity) — a protocol-level failure — never for a decodable query.
 *
 * <p>(+) GetCBOR(36) is now answered: the set-snapshot active-stake distribution filtered to the
 * queried pool set with the full total (upstream's {@code Map.restrictKeys} + unchanged {@code
 * pdTotalActiveStake}, cardano-ledger {@code a8202cd7f3} {@code Api/State/Query.hs:825-833}), in
 * the same tag-24 framing as every other GetCBOR reply. (-) an unsynced node answers the wrapped
 * empty distribution ({@code [{}, 1]}); a genuinely undecodable GetCBOR inner query still fails
 * closed, matching upstream's codec failure.
 *
 * <p>Red on {@code 766879033}: the GetCBOR(36) dispatcher call throws {@code
 * UnsupportedOperationException} (the server then closes the bearer). Green after: it returns the
 * {@code [1, …]} result and the acquired session survives.
 */
final class Regression_n2c39_1_getcbor_pool_distr2 {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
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

  /**
   * Era-6 GetCBOR(GetPoolDistr2, Nothing): [0,[0,[6,[9,[36,[]]]]] — the --current query. Note
   * uint 36 needs the one-byte form ({@code 18 24}); bare {@code 24} is a major-type-1
   * negative int.
   */
  private static final String QUERY_36_ALL = "82 00 82 00 82 06 82 09 82 18 24 80";

  /**
   * The upstream golden inner result for a single keyless pool with stake 1 of 1 (ouroboros-consensus
   * {@code 0ce94ef21} {@code golden/cardano/QueryVersion3/CardanoNodeToClientVersion17/}
   * {@code Result_Conway_StakeDistribution2}, {@code 81} envelope stripped): {@code PoolDistr =
   * [{pool: [1/1 (#6.30), 1, vrf32]}, 1]}. The Dijkstra golden at the same pin is byte-identical
   * (one keyless row, no BLS field under the then-current presence rule).
   */
  private static final String GOLDEN_POOL =
      "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541";

  private static final String GOLDEN_VRF =
      "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c";

  private static final String GOLDEN_INNER =
      "82 a1 581c " + GOLDEN_POOL + " 83 d81e 82 01 01 01 5820 " + GOLDEN_VRF + " 01";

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

  /** A 15-field pparams array (only the shape matters here; values unused). */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(0);
    }
    return w.toByteArray();
  }

  private static SnapshotNodeQueryState queryState(LedgerState ledger) {
    SnapshotNodeQueryState s = new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    if (ledger != null) {
      s.bindLedgerState(LedgerReadGate.confined(() -> ledger));
    }
    return s;
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(
        1_000_000L,
        340L,
        new Ratio(java.math.BigInteger.ONE, java.math.BigInteger.valueOf(50)),
        Credential.keyHash(h28(0x55)),
        List.of(Credential.keyHash(h28(0xaa))));
  }

  /**
   * Two pools with live stake: poolA (0x01, vrf 0x99) held by alice (90 UTxO + 10 rewards = 100),
   * poolB (0x02, vrf 0x98) held by bob (190 + 10 = 200). Circulation is 1000 (reserves =
   * 45e15 − 1000), so the ratios are 1/10 and 1/5 and the full total is 300.
   */
  private static LedgerState ledgerWithTwoPools() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(
                new StakeDelegationCerts.PoolDelegation(
                    Credential.keyHash(h28(0xaa)), h28(0x01)),
                new StakeDelegationCerts.PoolDelegation(
                    Credential.keyHash(h28(0xbb)), h28(0x02))),
            List.of(Credential.keyHash(h28(0xaa)), Credential.keyHash(h28(0xbb))),
            List.of(),
            List.of(
                new StakeDelegationCerts.PoolRegistration(h28(0x01), h32(0x99), poolParams()),
                new StakeDelegationCerts.PoolRegistration(h28(0x02), h32(0x98), poolParams())),
            List.of()));
    ls.seedIncrementalStakeByCredential(
        Map.of(Credential.keyHash(h28(0xaa)), 90L, Credential.keyHash(h28(0xbb)), 190L));
    ls.seedRewards(
        Map.of(Credential.keyHash(h28(0xaa)), 10L, Credential.keyHash(h28(0xbb)), 10L));
    ls.seedPots(new com.zw3rk.bean.ledger.conway.Pots(0L, 45_000_000_000_000_000L - 1000L, 0L));
    return ls;
  }

  private static byte[] innerOf(byte[] wrapped) {
    CborReader outer = new CborReader(MemorySegment.ofArray(wrapped));
    return outer.readCborInCbor().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }

  private static void assertPoolRow(
      CborReader r, byte[] poolId, long num, long den, long stake, byte[] vrf) {
    assertArrayEquals(poolId, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    assertEquals(3, r.readArrayHeader(), "IndividualPoolStake [ratio, totalStake, vrf]");
    assertEquals(30, r.readTag(), "ratio tag");
    assertEquals(2, r.readArrayHeader());
    assertEquals(num, r.readUInt());
    assertEquals(den, r.readUInt());
    assertEquals(stake, r.readUInt(), "individualTotalPoolStake");
    assertArrayEquals(vrf, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  // ----- (+) the encoder is byte-exact against the upstream golden ---------------------------

  @Test
  void poolDistrEncoderMatchesUpstreamGolden() {
    // The consensus V17 golden row: stake 1 of circulation 1 → 1 % 1 (#6.30), coin 1, vrf, and
    // the NonZero total 1. Conway and Dijkstra goldens at 0ce94ef21 are identical (keyless pool).
    byte[] inner =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    hex(GOLDEN_POOL), 1, hex(GOLDEN_VRF), Optional.empty())),
            1,
            false);
    assertArrayEquals(hex(GOLDEN_INNER), inner);
  }

  // ----- (+) GetCBOR(36) is answered, filtered like upstream ----------------------------------

  @Test
  void getCbor36AllPoolsServesFullDistribution() {
    byte[] wrapped = queryState(ledgerWithTwoPools()).poolDistr2Cbor(hex("80"), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader()); // [map, total]
    assertEquals(2, r.readMapHeader());
    assertPoolRow(r, h28(0x01), 1, 10, 100, h32(0x99));
    assertPoolRow(r, h28(0x02), 1, 5, 200, h32(0x98));
    assertEquals(300L, r.readUInt(), "pdTotalActiveStake is the full sum");
  }

  @Test
  void getCbor36FilterKeepsFullTotal() {
    // Upstream's Map.restrictKeys: the map holds only poolB, but the total stays the FULL 300 —
    // this is the row `query leadership-schedule --current` feeds the leader-value check.
    byte[] wrapped =
        queryState(ledgerWithTwoPools()).poolDistr2Cbor(poolIdSet(h28(0x02)), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readMapHeader());
    assertPoolRow(r, h28(0x02), 1, 5, 200, h32(0x98));
    assertEquals(300L, r.readUInt(), "filtered reply keeps the unfiltered total");
  }

  @Test
  void getCbor36EmptyFilterMeansAllPools() {
    // Upstream's `maybe Set.empty id`: Just ∅ is "all pools", like Nothing.
    CborWriter justEmpty = new CborWriter().writeArrayHeader(1).writeTag(258).writeArrayHeader(0);
    byte[] wrapped = queryState(ledgerWithTwoPools()).poolDistr2Cbor(justEmpty.toByteArray(), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader()); // [map, total]
    assertEquals(2, r.readMapHeader(), "Just ∅ serves every pool");
    assertPoolRow(r, h28(0x01), 1, 10, 100, h32(0x99));
    assertPoolRow(r, h28(0x02), 1, 5, 200, h32(0x98));
    assertEquals(300L, r.readUInt(), "filtered reply keeps the unfiltered total");
  }

  @Test
  void dispatcherAnswersGetCbor36WithoutClosing() {
    // Red on 766879033: answer() throws UnsupportedOperationException("unsupported
    // GetCBOR-wrapped query tag 36") and the server closes the bearer. Green: the [1, …]
    // result — the acquired session survives for the queries after it.
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public byte[] poolDistr2Cbor(byte[] maybePoolIdSetCbor, boolean dijkstra) {
            return StakingQueryCodec.wrapCbor(hex(GOLDEN_INNER));
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, stub);
    // tag-24 framing over the 74-byte inner: d8 18 58 4a (like the d8 18 45 5-byte precedent
    // in the GetStakeSnapshots empty test).
    assertArrayEquals(hex("81 d818 584a " + GOLDEN_INNER), d.answer(hex(QUERY_36_ALL)));
  }

  // ----- (-) empty and undecodable queries behave the way upstream does -----------------------

  @Test
  void getCbor36UnsyncedIsWrappedEmpty() {
    // No ledger bound: the wrapped empty distribution, not a closed bearer.
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2);
    assertArrayEquals(hex("81 d818 43 82 a0 01"), d.answer(hex(QUERY_36_ALL)));
  }

  @Test
  void getCborUnknownInnerTagStillFailsClosed() {
    // A query upstream's codec rejects (no such inner tag) is a protocol-level failure there too
    // (decodeShelleyQuery fails): bean still throws, and the server still ends the connection.
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2);
    assertThrows(
        RuntimeException.class, () -> d.answer(hex("82 00 82 00 82 06 82 09 81 18 63")));
  }

  @Test
  void getCbor36WrongArityFailsClosed() {
    // N2C27-1: [36] (length 1, no Maybe arg) is a malformed envelope, not a query.
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2);
    assertThrows(
        RuntimeException.class, () -> d.answer(hex("82 00 82 00 82 06 82 09 81 18 24")));
  }
}
