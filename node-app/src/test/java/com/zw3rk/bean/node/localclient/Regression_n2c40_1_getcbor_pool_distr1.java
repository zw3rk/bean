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
 * N2C40-1: {@code cardano-cli query leadership-schedule --current} (10.11.1) against bean dies
 * with {@code BearerClosed} — bean's GetCBOR switch answers inner tags 8/13/19/20/36 but not 21
 * ({@code GetPoolDistr}), so the server closes the whole bearer instead of answering.
 *
 * <p>The command's query list (cardano-cli {@code cardano-cli-10.11.0.0:Query/Run.hs} {@code
 * runQueryLeadershipScheduleCmd}, cardano-api {@code 10.17.0.0:Query/Internal/Expr.hs} +
 * {@code Type/QueryInMode.hs:614}): current era (HardFork 1), protocol parameters (Shelley 3),
 * protocol state (GetCBOR inner 13), era history (HardFork 0), epoch (Shelley 1) — all served —
 * then the pool distribution ({@code QueryPoolDistribution → GetCBOR(GetPoolDistr)}, inner 21).
 * Upstream answers it by delegating to {@code GetPoolDistr2} and converting ({@code
 * ouroboros-consensus Shelley/Ledger/Query.hs:450-451}: {@code GetPoolDistr mPoolIds ->
 * fromLedgerPoolDistr $ GetPoolDistr2 mPoolIds}), and the CLI decodes the result as the
 * consensus-copy {@code PoolDistr} (cardano-api {@code Type/QueryInMode.hs:407-425}: {@code
 * SerialisedPoolDistribution = Serialised Consensus.PoolDistr}) — the bare map {@code poolId →
 * [individualPoolStake, individualPoolStakeVrf]}, no trailing total. Newer CLIs use inner 36
 * ({@code GetPoolDistr2}) for the same step instead.
 *
 * <p>(+) GetCBOR(21) is now answered with the <em>set-snapshot</em> distribution — the same rows
 * as tag 36 (per-pool {@code poolStake_set / totalActiveStake_set}) in the legacy bare-map shape,
 * filtered to the queried pool set, in the same tag-24 framing as every other GetCBOR reply. (-)
 * a node with no bound ledger, or with snapshots not yet seeded, answers the wrapped bare empty
 * map ({@code d818 41 a0}); a genuinely undecodable GetCBOR inner query still fails closed.
 *
 * <p>Red before the fix: the dispatcher throws {@code UnsupportedOperationException}("unsupported
 * GetCBOR-wrapped query tag 21") and the server closes the bearer. Green after: it returns the
 * {@code [1, …]} result and the acquired session survives.
 */
final class Regression_n2c40_1_getcbor_pool_distr1 {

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
   * Era-6 GetCBOR(GetPoolDistr, Nothing): [0,[0,[6,[9,[21,[]]]]] — the --current query on
   * cardano-cli 10.x. Uint 21 is single-byte ({@code 0x15}).
   */
  private static final String QUERY_21_ALL = "82 00 82 00 82 06 82 09 82 15 80";

  private static final String GOLDEN_POOL =
      "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541";

  private static final String GOLDEN_VRF =
      "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c";

  /**
   * The consensus-copy golden inner for a single pool with stake 1 of total 1: the bare map
   * {@code {pool: [1/1 (#6.30), vrf32]}} — 2-field rows, no trailing total. 71 bytes ({@code
   * 0x47}).
   */
  private static final String GOLDEN_INNER_21 =
      "a1 581c " + GOLDEN_POOL + " 82 d81e 82 01 01 5820 " + GOLDEN_VRF;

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
   * 0x98) holds 200 — total active stake 300, σ 1/3 and 2/3.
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
   * 2000, and a live-only poolC (0x03, vrf 0x97) holds 5000 — while the set snapshot (epoch 10)
   * still says 100/200 of 300. Tag 21 must serve the snapshot (1/3, 2/3, no total, poolC
   * dropped), like tag 36 minus the ledger framing.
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

  private static byte[] innerOf(byte[] wrapped) {
    CborReader outer = new CborReader(MemorySegment.ofArray(wrapped));
    return outer.readCborInCbor().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }

  private static void assertLegacyPoolRow(
      CborReader r, byte[] poolId, long num, long den, byte[] vrf) {
    assertArrayEquals(poolId, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    assertEquals(2, r.readArrayHeader(), "consensus IndividualPoolStake [stake, vrf]");
    assertEquals(30, r.readTag(), "stake ratio tag");
    assertEquals(2, r.readArrayHeader());
    assertEquals(num, r.readUInt());
    assertEquals(den, r.readUInt());
    assertArrayEquals(vrf, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  // ----- (+) the legacy encoder is byte-exact -------------------------------------------------

  @Test
  void legacyEncoderMatchesConsensusCopyShape() {
    // A single pool with stake 1 of total 1 → the bare map {pool: [1/1 (#6.30), vrf32]}.
    byte[] inner =
        StakingQueryCodec.encodeLegacyPoolDistr(
            List.of(
                new StakingQueryCodec.IndividualPoolStake(
                    hex(GOLDEN_POOL), 1, hex(GOLDEN_VRF), Optional.empty())),
            1);
    assertArrayEquals(hex(GOLDEN_INNER_21), inner);
  }

  // ----- (+) GetCBOR(21) serves the set snapshot in the legacy shape ---------------------------

  @Test
  void getCbor21AllPoolsServesSetSnapshotNotLive() {
    // The set snapshot says 100/200 of 300 (σ 1/3, 2/3); the live state says 1000/2000/5000.
    // Upstream serves the snapshot, converted: bare map, no trailing total.
    byte[] wrapped = queryState(ledgerWithDivergentLive()).poolDistr1Cbor(hex("80"));
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readMapHeader(), "the live-only poolC is not in the set snapshot");
    assertLegacyPoolRow(r, h28(0x01), 1, 3, h32(0x99));
    assertLegacyPoolRow(r, h28(0x02), 2, 3, h32(0x98));
    assertEquals(false, r.hasRemaining(), "no trailing total in the consensus-copy shape");
  }

  @Test
  void getCbor21FilterRestrictsToQueriedPool() {
    // Upstream's Map.restrictKeys: the map holds only poolB — this is the row `query
    // leadership-schedule --current` feeds the leader-value check.
    byte[] wrapped =
        queryState(ledgerWithDivergentLive()).poolDistr1Cbor(poolIdSet(h28(0x02)));
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(1, r.readMapHeader());
    assertLegacyPoolRow(r, h28(0x02), 2, 3, h32(0x98));
    assertEquals(false, r.hasRemaining());
  }

  @Test
  void getCbor21EmptyFilterMeansAllPools() {
    // Upstream's `maybe Set.empty id`: Just ∅ is "all pools", like Nothing.
    CborWriter justEmpty = new CborWriter().writeArrayHeader(1).writeTag(258).writeArrayHeader(0);
    byte[] wrapped =
        queryState(ledgerWithDivergentLive()).poolDistr1Cbor(justEmpty.toByteArray());
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(wrapped)));
    assertEquals(2, r.readMapHeader(), "Just ∅ serves every set-snapshot pool");
    assertLegacyPoolRow(r, h28(0x01), 1, 3, h32(0x99));
    assertLegacyPoolRow(r, h28(0x02), 2, 3, h32(0x98));
    assertEquals(false, r.hasRemaining());
  }

  @Test
  void getCbor21AfterBoundaryRotationServesNewSet() {
    // Before the tick epoch 10 serves the set (1/3, 2/3, no total); after, epoch 11 serves the
    // old mark (4/9, 5/9) — poolDistributionForEpoch tracks upstream's nesPd across the rotation.
    LedgerState ls = ledgerWithDivergentLive();
    byte[] before = queryState(ls).poolDistr1Cbor(hex("80"));
    CborReader r = new CborReader(MemorySegment.ofArray(innerOf(before)));
    assertEquals(2, r.readMapHeader());
    assertLegacyPoolRow(r, h28(0x01), 1, 3, h32(0x99));
    assertEquals(11L, ls.currentEpoch() + 1, "sanity: still epoch 10 before the tick");
    ls.tickEpoch();
    assertEquals(11L, ls.currentEpoch(), "tickEpoch advances the epoch");
    byte[] after = queryState(ls).poolDistr1Cbor(hex("80"));
    CborReader r2 = new CborReader(MemorySegment.ofArray(innerOf(after)));
    assertEquals(2, r2.readMapHeader());
    assertLegacyPoolRow(r2, h28(0x01), 4, 9, h32(0x99));
    assertLegacyPoolRow(r2, h28(0x02), 5, 9, h32(0x98));
    assertEquals(false, r2.hasRemaining());
  }

  @Test
  void dispatcherAnswersGetCbor21WithoutClosing() {
    // Red before the fix: answer() throws UnsupportedOperationException("unsupported
    // GetCBOR-wrapped query tag 21") and the server closes the bearer. Green: the [1, …]
    // result — the acquired session survives for the queries after it.
    NodeQueryState stub =
        new NodeQueryState() {
          @Override
          public byte[] poolDistr1Cbor(byte[] maybePoolIdSetCbor) {
            return StakingQueryCodec.wrapCbor(hex(GOLDEN_INNER_21));
          }
        };
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, stub);
    // tag-24 framing over the 71-byte inner: d8 18 58 47.
    assertArrayEquals(hex("81 d818 5847 " + GOLDEN_INNER_21), d.answer(hex(QUERY_21_ALL)));
  }

  // ----- (-) empty and undecodable queries behave the way upstream does -----------------------

  @Test
  void getCbor21UnsyncedIsWrappedBareEmptyMap() {
    // No ledger bound: the wrapped bare empty map, not a closed bearer.
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2);
    assertArrayEquals(hex("81 d818 41 a0"), d.answer(hex(QUERY_21_ALL)));
  }

  @Test
  void getCbor21SnapshotsUnseededIsWrappedBareEmptyMap() {
    // Ledger bound but snapshots never seeded (currentEpoch -1): no set snapshot exists yet, so
    // the answer is the wrapped bare empty map — the same bytes as unsynced.
    LedgerState ls = new LedgerState();
    assertEquals(-1L, ls.currentEpoch(), "sanity: no snapshots seeded");
    SnapshotNodeQueryState s = queryState(ls);
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2, s);
    assertArrayEquals(hex("81 d818 41 a0"), d.answer(hex(QUERY_21_ALL)));
  }

  @Test
  void getCbor21WrongArityFailsClosed() {
    // N2C27-1: [21] (length 1, no Maybe arg) is a malformed envelope, not a query.
    LocalStateQueryDispatcher d = new LocalStateQueryDispatcher(2);
    assertThrows(
        RuntimeException.class, () -> d.answer(hex("82 00 82 00 82 06 82 09 81 15")));
  }
}
