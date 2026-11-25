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
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * N2C39-1: {@code cardano-cli query leadership-schedule --current} (10.15.1) against bean dies
 * with {@code BearerClosed} — bean's GetCBOR switch answers inner tags 13/19/20 but not 36
 * ({@code GetPoolDistr2}), so the server closes the whole Bearer [REDACTED] of answering.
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
 * Bearer [REDACTED] what upstream does only for a query its codec <em>rejects</em> (unknown tag, bad
 * arity) — a protocol-level failure — never for a decodable query.
 *
 * <p>(+) GetCBOR(36) is now answered with the <em>set-snapshot</em> distribution — upstream's
 * {@code nesPd} (cardano-ledger {@code a8202cd7f3} {@code Api/State/Query.hs:825-833}), the σ the
 * leader check consumes: per-pool {@code poolStake_set / totalActiveStake_set}, the pool's
 * snapshot stake, the snapshot total — filtered to the queried pool set with the full total
 * (upstream's {@code Map.restrictKeys} + unchanged {@code pdTotalActiveStake}), in the same
 * tag-24 framing as every other GetCBOR reply. (-) a node with no bound ledger, or with
 * snapshots not yet seeded, answers the wrapped empty distribution ({@code [{}, 1]}); a
 * genuinely undecodable GetCBOR inner query still fails closed, matching upstream's codec
 * failure. The Dijkstra (version-12) row form is always 4 fields ({@code SNothing} as {@code
 * 80}), matching what the Dijkstra client decodes.
 *
 * <p>Red on {@code 766879033}: the GetCBOR(36) dispatcher call throws {@code
 * UnsupportedOperationException} (the server then closes the bearer). Green after: it returns
 * the {@code [1, …]} result and the acquired session survives. Red on {@code 37c50298b} (r1):
 * the set-snapshot semantic tests below fail — that revision serves the LIVE
 * total-stake-fraction distribution over circulation instead of the set snapshot.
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
   * [{pool: [1/1 (#6.30), 1, vrf32]}, 1]}. Conway encodes (and the Conway client decodes) rows at
   * version 9 — always 3 fields — so this golden is the tag-36 Conway oracle too (both are
   * {@code encodeListLen 2 <> map <> total} with an identically gated row at {@code
   * a8202cd7f3}).
   */
  private static final String GOLDEN_POOL =
      "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541";

  private static final String GOLDEN_VRF =
      "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c";

  private static final String GOLDEN_INNER =
      "82 a1 581c " + GOLDEN_POOL + " 83 d81e 82 01 01 01 5820 " + GOLDEN_VRF + " 01";

  /**
   * The Dijkstra (version-12) form of the same golden pool: every row is 4 fields, and a keyless
   * pool's {@code SNothing} is {@code 80} (cardano-ledger {@code a8202cd7f3} {@code
   * PoolDistr.hs:89-96} + {@code Encoder.hs:331-333}; the client decodes with {@code
   * fromEraCBOR @DijkstraEra}, version 12, so a 3-field row would fail its decode).
   */
  private static final String GOLDEN_INNER_DIJKSTRA =
      "82 a1 581c " + GOLDEN_POOL + " 84 d81e 82 01 01 01 5820 " + GOLDEN_VRF + " 80 01";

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

  /** {@code [bstr96, bstr48]} — the raw BLS key bytes {@code PoolParameters#rawLeiosKey} holds. */
  private static byte[] rawBlsKey() {
    return hex("82 5860" + "c1".repeat(96) + "5830" + "d2".repeat(48));
  }

  private static Map<Credential, Long> stakeOf(Object[][] rows) {
    Map<Credential, Long> out = new HashMap<>();
    for (Object[] r : rows) {
      out.put(Credential.keyHash((byte[]) r[0]), (Long) r[1]);
    }
    return out;
  }

  private static Map<Credential, byte[]> delegationsOf(Object[][] rows) {
    Map<Credential, byte[]> out = new HashMap<>();
    for (Object[] r : rows) {
      out.put(Credential.keyHash((byte[]) r[0]), (byte[]) r[1]);
    }
    return out;
  }

  private static Map<String, byte[]> vrfsOf(Object[][] rows) {
    Map<String, byte[]> out = new HashMap<>();
    for (Object[] r : rows) {
      out.put(BytesKey.of((byte[]) r[0]).toHex(), (byte[]) r[1]);
    }
    return out;
  }

  /**
   * The set snapshot governing epoch 10: poolA (0x01, vrf 0x99) holds 100, poolB (0x02, vrf
   * 0x98) holds 200 — total active stake 300, σ 1/3 and 2/3. No frozen pool params (a snapshot
   * predating L-PPFREEZE), so Dijkstra rows take the legacy current-registration BLS fallback.
   */
  private static StakeSnapshot setSnapshotEpoch10() {
    return new StakeSnapshot(
        stakeOf(new Object[][] {{h28(0xaa), 100L}, {h28(0xbb), 200L}}),
        delegationsOf(new Object[][] {{h28(0xaa), h28(0x01)}, {h28(0xbb), h28(0x02)}}),
        vrfsOf(new Object[][] {{h28(0x01), h32(0x99)}, {h28(0x02), h32(0x98)}}));
  }

  /**
   * The mark snapshot frozen during epoch 10 (next epoch's set): poolA holds 400, poolB 500 —
   * total 900, σ 4/9 and 5/9.
   */
  private static StakeSnapshot markSnapshotEpoch10() {
    return new StakeSnapshot(
        stakeOf(new Object[][] {{h28(0xaa), 400L}, {h28(0xbb), 500L}}),
        delegationsOf(new Object[][] {{h28(0xaa), h28(0x01)}, {h28(0xbb), h28(0x02)}}),
        vrfsOf(new Object[][] {{h28(0x01), h32(0x99)}, {h28(0x02), h32(0x98)}}));
  }

  /**
   * A ledger whose LIVE state diverges from the set snapshot: live, poolA holds 1000, poolB
   * 2000, and a live-only poolC (0x03, vrf 0x97) holds 5000 with circulation 30000 — while the
   * set snapshot (epoch 10) still says 100/200 of 300. The old (37c50298b) code serves the live
   * numbers (1/30, 1/15, 1/6 of circulation, total 8000, poolC included); the fixed code serves
   * the set snapshot (1/3, 2/3, total 300, poolC dropped).
   */
  private static LedgerState ledgerWithDivergentLive() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(
                new StakeDelegationCerts.PoolDelegation(
                    Credential.keyHash(h28(0xaa)), h28(0x01)),
                new StakeDelegationCerts.PoolDelegation(
                    Credential.keyHash(h28(0xbb)), h28(0x02)),
                new StakeDelegationCerts.PoolDelegation(
                    Credential.keyHash(h28(0xcc)), h28(0x03))),
            List.of(
                Credential.keyHash(h28(0xaa)),
                Credential.keyHash(h28(0xbb)),
                Credential.keyHash(h28(0xcc))),
            List.of(),
            List.of(
                new StakeDelegationCerts.PoolRegistration(h28(0x01), h32(0x99), poolParams()),
                new StakeDelegationCerts.PoolRegistration(h28(0x02), h32(0x98), poolParams()),
                new StakeDelegationCerts.PoolRegistration(h28(0x03), h32(0x97), poolParams())),
            List.of()));
    ls.seedIncrementalStakeByCredential(
        Map.of(
            Credential.keyHash(h28(0xaa)), 900L,
            Credential.keyHash(h28(0xbb)), 1900L,
            Credential.keyHash(h28(0xcc)), 4900L));
    ls.seedRewards(
        Map.of(
            Credential.keyHash(h28(0xaa)), 100L,
            Credential.keyHash(h28(0xbb)), 100L,
            Credential.keyHash(h28(0xcc)), 100L));
    ls.seedPots(new Pots(0L, 45_000_000_000_000_000L - 30000L, 0L)); // circulation 30000
    ls.seedSnapshots(markSnapshotEpoch10(), setSnapshotEpoch10(), setSnapshotEpoch10(), 10);
    return ls;
  }

  /**
   * A ledger whose set snapshot carries frozen pool params: poolK (0x01) froze WITH a BLS key
   * while its current registration has none, poolU (0x02) froze WITHOUT one while its current
   * registration has one. A Dijkstra row must carry the frozen key state either way (upstream's
   * {@code spssBlsKey}): poolK's row wraps the key, poolU's row is {@code 80}.
   */
  private static LedgerState ledgerWithFrozenBlsSplit() {
    LedgerState ls = new LedgerState();
    PoolParameters keyed = poolParams().withLeiosKey(Optional.of(rawBlsKey()));
    PoolParameters plain = poolParams();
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
                // Current registrations: 0x01 keyless, 0x02 keyed — the opposite of the freeze.
                new StakeDelegationCerts.PoolRegistration(h28(0x01), h32(0x99), plain),
                new StakeDelegationCerts.PoolRegistration(h28(0x02), h32(0x98), keyed)),
            List.of()));
    // Live stake mirrors the snapshot (100/200) with its own circulation so the old
    // live-over-circulation code answers 1/300 and 1/150 of 30000 instead of the snapshot's
    // 1/3 and 2/3 of 300.
    ls.seedIncrementalStakeByCredential(
        Map.of(Credential.keyHash(h28(0xaa)), 100L, Credential.keyHash(h28(0xbb)), 200L));
    ls.seedPots(new Pots(0L, 45_000_000_000_000_000L - 30000L, 0L)); // circulation 30000
    Map<String, PoolParameters> frozenParams = new HashMap<>();
    frozenParams.put(
        BytesKey.of(h28(0x01)).toHex(), poolParams().withLeiosKey(Optional.of(rawBlsKey())));
    frozenParams.put(BytesKey.of(h28(0x02)).toHex(), poolParams());
    StakeSnapshot set =
        new StakeSnapshot(
            stakeOf(new Object[][] {{h28(0xaa), 100L}, {h28(0xbb), 200L}}),
            delegationsOf(new Object[][] {{h28(0xaa), h28(0x01)}, {h28(0xbb), h28(0x02)}}),
            vrfsOf(new Object[][] {{h28(0x01), h32(0x99)}, {h28(0x02), h32(0x98)}}),
            frozenParams);
    ls.seedSnapshots(set, set, set, 10);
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

  /**
   * Assert a Dijkstra (version-12) row: 4 fields, and the 4th is either the 1-element wrapped
   * BLS key ({@code expectedBls} non-null) or the empty array ({@code SNothing}, {@code 80}).
   */
  private static void assertDijkstraPoolRow(
      CborReader r, byte[] poolId, long num, long den, long stake, byte[] vrf, byte[] expectedBls) {
    assertArrayEquals(poolId, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    assertEquals(4, r.readArrayHeader(), "Dijkstra IndividualPoolStake has 4 fields");
    assertEquals(30, r.readTag(), "ratio tag");
    assertEquals(2, r.readArrayHeader());
    assertEquals(num, r.readUInt());
    assertEquals(den, r.readUInt());
    assertEquals(stake, r.readUInt(), "individualTotalPoolStake");
    assertArrayEquals(vrf, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    if (expectedBls == null) {
      assertEquals(0, r.readArrayHeader(), "SNothing is the empty array (0x80)");
    } else {
      assertEquals(1, r.readArrayHeader(), "SJust is a 1-element array");
      assertArrayEquals(
          expectedBls, r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    }
  }

  // ----- (+) the encoder is byte-exact against the upstream goldens ---------------------------

  @Test
  void poolDistrEncoderMatchesUpstreamGolden() {
    // The consensus V17 Conway golden row: stake 1 of circulation 1 → 1 % 1 (#6.30), coin 1, vrf, and
    // the NonZero total 1.
    byte[] inner =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    hex(GOLDEN_POOL), 1, hex(GOLDEN_VRF), Optional.empty())),
            1,
            false);
    assertArrayEquals(hex(GOLDEN_INNER), inner);
  }

  @Test
  void poolDistrEncoderDijkstraKeylessPoolHasEmptyFourthField() {
    // cardano-ledger a8202cd7f3 PoolDistr.hs:89-96: at version ≥ 12 EVERY row is 4 fields, with
    // SNothing as 80. Red on 37c50298b: that revision emits the 3-field presence-rule form.
    byte[] inner =
        StakingQueryCodec.encodePoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    hex(GOLDEN_POOL), 1, hex(GOLDEN_VRF), Optional.empty())),
            1,
            true);
    assertArrayEquals(hex(GOLDEN_INNER_DIJKSTRA), inner);
  }

  // ----- (+) GetCBOR(36) serves the set snapshot ------------------------------------------------

  @Test
  void getCbor36AllPoolsServesSetSnapshotNotLive() {
    // The set snapshot says 100/200 of 300 (σ 1/3, 2/3); the live state says 1000/2000/5000 of
    // circulation 30000 with an extra live-only poolC. Upstream serves the snapshot.
    // Red on 37c50298b: serves 1/30, 1/15, 1/6 of 30000 with total 8000 and a poolC row.
    byte[] wrapped = queryState(ledgerWithDivergentLive()).poolDistr2Cbor(hex("80"), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader()); // [map, total]
    assertEquals(2, r.readMapHeader(), "the live-only poolC is not in the set snapshot");
    assertPoolRow(r, h28(0x01), 1, 3, 100, h32(0x99));
    assertPoolRow(r, h28(0x02), 2, 3, 200, h32(0x98));
    assertEquals(300L, r.readUInt(), "pdTotalActiveStake is the snapshot total");
  }

  @Test
  void getCbor36FilterKeepsFullTotal() {
    // Upstream's Map.restrictKeys: the map holds only poolB, but the total stays the FULL 300 —
    // this is the row `query leadership-schedule --current` feeds the leader-value check.
    byte[] wrapped =
        queryState(ledgerWithDivergentLive()).poolDistr2Cbor(poolIdSet(h28(0x02)), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readMapHeader());
    assertPoolRow(r, h28(0x02), 2, 3, 200, h32(0x98));
    assertEquals(300L, r.readUInt(), "filtered reply keeps the unfiltered snapshot total");
  }

  @Test
  void getCbor36EmptyFilterMeansAllPools() {
    // Upstream's `maybe Set.empty id`: Just ∅ is "all pools", like Nothing.
    CborWriter justEmpty = new CborWriter().writeArrayHeader(1).writeTag(258).writeArrayHeader(0);
    byte[] wrapped = queryState(ledgerWithDivergentLive()).poolDistr2Cbor(justEmpty.toByteArray(), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader()); // [map, total]
    assertEquals(2, r.readMapHeader(), "Just ∅ serves every set-snapshot pool");
    assertPoolRow(r, h28(0x01), 1, 3, 100, h32(0x99));
    assertPoolRow(r, h28(0x02), 2, 3, 200, h32(0x98));
    assertEquals(300L, r.readUInt(), "pdTotalActiveStake is the snapshot total");
  }

  @Test
  void getCbor36AfterBoundaryRotationServesNewSet() {
    // The boundary moment: `tickEpoch` rotates set ← mark and advances the epoch in one step, so
    // poolDistributionForEpoch(currentEpoch) — and this query — tracks upstream's nesPd across it.
    // Before the tick epoch 10 serves the set (1/3, 2/3 of 300); after, epoch 11 serves the old
    // mark (4/9, 5/9 of 900).
    LedgerState ls = ledgerWithDivergentLive();
    byte[] before = queryState(ls).poolDistr2Cbor(hex("80"), false);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(before)));
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readMapHeader());
    assertPoolRow(r, h28(0x01), 1, 3, 100, h32(0x99));
    assertEquals(11L, ls.currentEpoch() + 1, "sanity: still epoch 10 before the tick");
    ls.tickEpoch();
    assertEquals(11L, ls.currentEpoch(), "tickEpoch advances the epoch");
    byte[] after = queryState(ls).poolDistr2Cbor(hex("80"), false);
    CborReader r2 = new CborReader(MemorySegment.ofArray(innerOf(after)));
    assertEquals(2, r2.readArrayHeader());
    assertEquals(2, r2.readMapHeader());
    assertPoolRow(r2, h28(0x01), 4, 9, 400, h32(0x99));
    assertPoolRow(r2, h28(0x02), 5, 9, 500, h32(0x98));
    assertEquals(900L, r2.readUInt(), "after rotation the total is the old mark's total");
  }

  @Test
  void getCbor36DijkstraKeylessPoolsHaveEmptyFourthField() {
    // The set snapshot pools hold no BLS key (legacy snapshot without frozen params; current
    // registrations keyless too): Dijkstra rows are 4 fields with 80. The σ stays the set
    // snapshot's: 1/3 and 2/3 of 300.
    // Red on 37c50298b: keyless Dijkstra rows are 3 fields.
    byte[] wrapped = queryState(ledgerWithDivergentLive()).poolDistr2Cbor(hex("80"), true);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readMapHeader());
    assertDijkstraPoolRow(r, h28(0x01), 1, 3, 100, h32(0x99), null);
    assertDijkstraPoolRow(r, h28(0x02), 2, 3, 200, h32(0x98), null);
    assertEquals(300L, r.readUInt());
  }

  @Test
  void getCbor36DijkstraUsesFrozenBlsKeyNotCurrent() {
    // Upstream reads the snapshot-frozen key (spssBlsKey): pool 0x01 froze WITH a key (current
    // registration: none) → wrapped key; pool 0x02 froze WITHOUT one (current: keyed) → 80.
    byte[] wrapped = queryState(ledgerWithFrozenBlsSplit()).poolDistr2Cbor(hex("80"), true);
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readMapHeader());
    assertDijkstraPoolRow(r, h28(0x01), 1, 3, 100, h32(0x99), rawBlsKey());
    assertDijkstraPoolRow(r, h28(0x02), 2, 3, 200, h32(0x98), null);
    assertEquals(300L, r.readUInt());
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
  void getCbor36SnapshotsUnseededIsWrappedEmpty() {
    // Ledger bound but snapshots never seeded (currentEpoch -1): no set snapshot exists yet, so
    // the answer is the wrapped empty distribution — the same bytes as unsynced. An SPO seeing
    // "stake pool has no stake" on this is looking at a node that has not bound its ledger yet.
    LedgerState ls = new LedgerState();
    assertEquals(-1L, ls.currentEpoch(), "sanity: no snapshots seeded");
    SnapshotNodeQueryState s = queryState(ls);
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, s);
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
