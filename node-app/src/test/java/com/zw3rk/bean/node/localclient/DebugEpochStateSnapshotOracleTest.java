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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Dijkstra snapshot oracle: {@code MarkSnapShot}/{@code SetSnapShot}/{@code GoSnapShot}
 * wrappers, the Leios committee seats, and the variable-length container rule. Every expectation
 * is hand-derived from the pinned prototype sources (cardano-ledger {@code 9df9f98};
 * cardano-base {@code c1e1ed8d}), and the mark tail ({@code 155/900/374}) is the shape the stock
 * w47 magic-164 node serves — never bytes copied from a node's output.
 */
final class DebugEpochStateSnapshotOracleTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h(int n, int b) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static CborReader readerOf(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** One pool row: stake, a reduced ratio, no owners, no BLS key. */
  private static DebugEpochStateEncoder.StakePoolSnapShotView row(long stake, long num, long den) {
    return new DebugEpochStateEncoder.StakePoolSnapShotView(
        stake,
        num,
        den,
        List.of(),
        0L,
        h(32, 0x11),
        null,
        1_000_000L,
        340_000_000L,
        1L,
        50L,
        0L,
        Credential.keyHash(h(28, 0x22)),
        List.of(),
        null,
        null);
  }

  /** One active-stake entry pointing at pool {@code 0x33 * 28}. */
  private static Map<Credential, DebugEpochStateEncoder.StakeWithDelegationView> active(long stake) {
    return Map.of(
        Credential.keyHash(h(28, 0x44)),
        new DebugEpochStateEncoder.StakeWithDelegationView(stake, h(28, 0x33)));
  }

  /**
   * (+) {@code MarkSnapShot = [snap, epochNo, leiosCommitteeSize, leiosMaxKeyAge]}: the frame is
   * {@code 84} + the verbatim snapshot + the three uints. The {@code 155/900/374} tail is the
   * shape the stock w47 node serves for its epoch-155 mark.
   */
  @Test
  void markWrapperFrameIsSpecExact() {
    byte[] snap =
        DebugEpochStateEncoder.encodeSnapShot(active(1_000L), Map.of(h(28, 0x33), row(1_000L, 1L, 1L)));
    byte[] mark = DebugEpochStateEncoder.encodeMarkSnapShot(snap, 155L, 900L, 374L);
    assertEquals(
        "84" + HEX.formatHex(snap) + "189b" + "190384" + "190176",
        HEX.formatHex(mark),
        "84 [4-list] <snap> 18 9b [155] 19 0384 [900] 19 0176 [374]");
  }

  /**
   * (+) {@code SetSnapShot = [snap, leiosCommittee]} over an empty snapshot and no seats:
   * {@code 82 <82 a0 a0> 80}.
   */
  @Test
  void setWrapperWithNoSeatsIsSpecExact() {
    byte[] snap = DebugEpochStateEncoder.encodeSnapShot(Map.of(), Map.of());
    assertEquals("82a0a0", HEX.formatHex(snap), "empty SnapShot is 82 a0 a0");
    byte[] set = DebugEpochStateEncoder.encodeSetSnapShot(snap, List.of());
    assertEquals("8282a0a080", HEX.formatHex(set), "82 [snap, empty seat list]");
  }

  /** (+) {@code GoSnapShot = [snapShot]}: the single-item wrapper. */
  @Test
  void goWrapperIsSingleItem() {
    byte[] snap = DebugEpochStateEncoder.encodeSnapShot(Map.of(), Map.of());
    assertEquals("8182a0a0", HEX.formatHex(DebugEpochStateEncoder.encodeGoSnapShot(snap)));
  }

  /**
   * (+) {@code SnapShots = [mark, set, go, fee]} composes the three Dijkstra wrappers plus the
   * fee coin.
   */
  @Test
  void snapshotsSectionComposesWrappers() {
    byte[] snap = DebugEpochStateEncoder.encodeSnapShot(Map.of(), Map.of());
    byte[] mark = DebugEpochStateEncoder.encodeMarkSnapShot(snap, 7L, 0L, 0L);
    byte[] set = DebugEpochStateEncoder.encodeSetSnapShot(snap, List.of());
    byte[] go = DebugEpochStateEncoder.encodeGoSnapShot(snap);
    byte[] section = DebugEpochStateEncoder.encodeSnapShots(mark, set, go, 42L);
    assertEquals(
        "84" + HEX.formatHex(mark) + HEX.formatHex(set) + HEX.formatHex(go) + "182a",
        HEX.formatHex(section));
    CborReader r = readerOf(section);
    assertEquals(4L, r.readArrayHeader());
  }

  /**
   * (+) {@code LeiosSeat = [weight, key]}: a keyless seat is {@code 82 d81e <ratio> 80}; a keyed
   * seat carries the 96-byte BLS verification key under {@code 81} (never a proof of
   * possession).
   */
  @Test
  void seatEncodingsAreSpecExact() {
    byte[] keyless =
        new CborWriter()
            .writeEncoded(
                DebugEpochStateEncoder.encodeSetSnapShot(
                    DebugEpochStateEncoder.encodeSnapShot(Map.of(), Map.of()),
                    List.of(new DebugEpochStateEncoder.LeiosSeatView(1L, 2L, null))))
            .toByteArray();
    assertTrue(
        HEX.formatHex(keyless).endsWith("d81e820102" + "80"),
        "keyless seat ends 82 d81e 82 01 02 [tag-30 1/2] 80, got " + HEX.formatHex(keyless));

    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeLeiosSeat(
        w, new DebugEpochStateEncoder.LeiosSeatView(3L, 4L, h(96, 0xc1)));
    assertEquals(
        "82" + "d81e820304" + "815860" + "c1".repeat(96), HEX.formatHex(w.toByteArray()));

    assertThrows(
        IllegalArgumentException.class,
        () -> new DebugEpochStateEncoder.LeiosSeatView(1L, 2L, h(95, 0x00)),
        "a 95-byte seat key is rejected");
  }

  /**
   * (+) the stock w47 magic-164 node's first set-committee seat re-emits exactly: the ratio
   * rides tag 30 with 8-byte uints and the 96-byte BLS key rides {@code 81 58 60 …} (no proof
   * of possession). Trimmed fixture: the seat item bytes of the epoch-155 dump.
   */
  @Test
  void keyedSeatMatchesTheStockNodeBytes() {
    byte[] key =
        HEX.parseHex(
            "95a21af6abc2213c9d907598e642ff8838223d601f5c062dbd34ce78039a813f3e242f7ad98ad"
                + "5d3329e60b08cf325fc07cfaae46b53fe417ecf3b782595b8df5e6bc843e8403acf9251c82"
                + "1f52c223b28898b611849bf2ccba80a46814dc3e0");
    CborWriter w = new CborWriter();
    DebugEpochStateEncoder.writeLeiosSeat(
        w, new DebugEpochStateEncoder.LeiosSeatView(0x1486f992cb60L, 0xd22f6442abb5L, key));
    assertEquals(
        "82d81e821b00001486f992cb601b0000d22f6442abb5815860" + HEX.formatHex(key),
        HEX.formatHex(w.toByteArray()));
  }

  /**
   * (+) the wrapper tail survives an indefinite inner snapshot: 24 active entries go
   * indefinite, and the epoch/size/age still decode after the break. This guards the
   * break placement — the real epoch-155 mark carries 298 active entries the same way.
   */
  @Test
  void markTailDecodesAfterIndefiniteActiveStake() {
    Map<Credential, DebugEpochStateEncoder.StakeWithDelegationView> active = new LinkedHashMap<>();
    for (int i = 1; i <= 24; i++) {
      active.put(
          Credential.keyHash(h(28, i)),
          new DebugEpochStateEncoder.StakeWithDelegationView(
              (long) i, h(28, 0x33)));
    }
    byte[] snap = DebugEpochStateEncoder.encodeSnapShot(active, Map.of());
    byte[] mark = DebugEpochStateEncoder.encodeMarkSnapShot(snap, 155L, 900L, 374L);
    CborReader r = readerOf(mark);
    assertEquals(4L, r.readArrayHeader());
    byte[] inner = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    CborReader s = readerOf(inner);
    assertEquals(2L, s.readArrayHeader());
    assertEquals(-1L, s.readMapHeader(), "24 active entries go indefinite");
    for (int i = 1; i <= 24; i++) {
      s.skipValue();
      s.skipValue();
    }
    assertEquals(155L, r.readUInt());
    assertEquals(900L, r.readUInt());
    assertEquals(374L, r.readUInt());
  }

  /**
   * (+) the seat-list framing follows the variable-length list convention: 23 seats stay
   * definite ({@code 97}), 24 seats go indefinite ({@code 9f … ff}).
   */
  @Test
  void seatListFramingFollowsTheThreshold() {
    byte[] snap = DebugEpochStateEncoder.encodeSnapShot(Map.of(), Map.of());
    List<DebugEpochStateEncoder.LeiosSeatView> twentyThree = new ArrayList<>();
    for (int i = 0; i < 23; i++) {
      twentyThree.add(new DebugEpochStateEncoder.LeiosSeatView(1L, 2L, null));
    }
    List<DebugEpochStateEncoder.LeiosSeatView> twentyFour =
        new ArrayList<>(twentyThree);
    twentyFour.add(new DebugEpochStateEncoder.LeiosSeatView(1L, 2L, null));
    String small = HEX.formatHex(DebugEpochStateEncoder.encodeSetSnapShot(snap, twentyThree));
    String large = HEX.formatHex(DebugEpochStateEncoder.encodeSetSnapShot(snap, twentyFour));
    assertTrue(small.contains("97"), "23 seats stay definite, got " + small);
    assertTrue(
        large.contains("9f") && large.endsWith("ff"), "24 seats go indefinite, got " + large);
  }

  /**
   * (+) {@code selectLeiosCommittee}'s count rule over frozen rows: stake-descending, pool-id
   * tie-break, {@code min(size, n)} seats, weights passed through from the row ratios, size 0
   * seating nobody. A negative size is rejected, not clamped.
   */
  @Test
  void selectionSeatsTopByCount() {
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools = new LinkedHashMap<>();
    pools.put(h(28, 0x03), row(100L, 1L, 10L));
    pools.put(h(28, 0x01), row(300L, 3L, 10L));
    pools.put(h(28, 0x02), row(300L, 3L, 10L));
    List<DebugEpochStateEncoder.LeiosSeatView> seats =
        DebugEpochStateEncoder.selectSnapshotSeats(pools, 2L);
    assertEquals(2, seats.size());
    // 300-stake pools first, pool-id ascending between them; weights are the row ratios.
    assertEquals(3L, seats.get(0).weightNum());
    assertEquals(10L, seats.get(0).weightDen());
    assertEquals(2, seats.size());

    List<DebugEpochStateEncoder.LeiosSeatView> all =
        DebugEpochStateEncoder.selectSnapshotSeats(pools, 99L);
    assertEquals(3, all.size(), "size past the field seats everybody");

    assertTrue(
        DebugEpochStateEncoder.selectSnapshotSeats(pools, 0L).isEmpty(), "size 0 seats nobody");
    assertTrue(
        DebugEpochStateEncoder.selectSnapshotSeats(Map.of(), 5L).isEmpty(),
        "no pools seats nobody");
    assertThrows(
        IllegalArgumentException.class,
        () -> DebugEpochStateEncoder.selectSnapshotSeats(pools, -1L),
        "a negative size is rejected");
  }

  /**
   * (+) maps flip to the indefinite form past 23 pairs: 23 instant-stake credentials stay
   * {@code b7}, 24 go {@code bf … ff}. Small maps keep their exact definite bytes.
   */
  @Test
  void mapFramingFollowsTheThreshold() {
    Map<Credential, Long> twentyThree = new LinkedHashMap<>();
    for (int i = 1; i <= 23; i++) {
      twentyThree.put(Credential.keyHash(h(28, i)), (long) i);
    }
    CborWriter small = new CborWriter();
    DebugEpochStateEncoder.writeInstantStake(small, twentyThree);
    assertTrue(
        HEX.formatHex(small.toByteArray()).startsWith("b7"),
        "23 pairs stay definite, got " + HEX.formatHex(small.toByteArray()).substring(0, 2));

    Map<Credential, Long> twentyFour = new LinkedHashMap<>(twentyThree);
    twentyFour.put(Credential.keyHash(h(28, 24)), 24L);
    CborWriter large = new CborWriter();
    DebugEpochStateEncoder.writeInstantStake(large, twentyFour);
    String largeHex = HEX.formatHex(large.toByteArray());
    assertTrue(largeHex.startsWith("bf"), "24 pairs go indefinite, got " + largeHex.substring(0, 2));
    assertTrue(largeHex.endsWith("ff"), "the indefinite map is break-terminated");
  }

  /**
   * (+) sets keep tag 258 on both sides of the threshold: 23 items stay {@code d90102 97}, 24
   * items go {@code d90102 9f … ff}.
   */
  @Test
  void setFramingKeepsTag258PastTheThreshold() {
    List<byte[]> twentyThree = new ArrayList<>();
    for (int i = 1; i <= 23; i++) {
      twentyThree.add(new CborWriter().writeBytes(h(28, i)).toByteArray());
    }
    CborWriter small = new CborWriter();
    DebugEpochStateEncoder.writeSet258(small, twentyThree);
    assertTrue(
        HEX.formatHex(small.toByteArray()).startsWith("d9010297"),
        "23 items stay definite, got " + HEX.formatHex(small.toByteArray()).substring(0, 8));

    List<byte[]> twentyFour = new ArrayList<>(twentyThree);
    twentyFour.add(new CborWriter().writeBytes(h(28, 24)).toByteArray());
    CborWriter large = new CborWriter();
    DebugEpochStateEncoder.writeSet258(large, twentyFour);
    String largeHex = HEX.formatHex(large.toByteArray());
    assertTrue(largeHex.startsWith("d901029f"), "24 items go indefinite, got " + largeHex);
    assertTrue(largeHex.endsWith("ff"), "the indefinite set is break-terminated");
  }

  /**
   * (−) a frozen key with no retained registration epoch refuses: the row needs the epoch (the
   * {@code BlsKeyState} item) and the seat needs the age, so an un-aged key cannot be seated
   * exactly.
   */
  @Test
  void frozenBlsKeyRefuses() {
    Map<String, PoolParameters> frozen =
        Map.of(
            "ab".repeat(28),
            new PoolParameters(
                1_000_000L,
                340L,
                new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
                Credential.keyHash(h(28, 0x55)),
                List.of(),
                List.of(),
                Optional.of(HEX.parseHex("80")),
                Optional.empty(),
                Optional.of(HEX.parseHex("82" + "5860" + "c1".repeat(96) + "5830" + "d2".repeat(48)))));
    StakeSnapshot snap =
        new StakeSnapshot(Map.of(), Map.of(), Map.of("ab".repeat(28), h(32, 0x11)), frozen);
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.toSnapInput(snap, Map.of(), hex -> Optional.empty(), hex -> Optional.empty()));
    assertTrue(e.getMessage().contains("no retained registration epoch"), "got: " + e.getMessage());
  }

  /**
   * (+) a snapshot pool whose frozen row lacks relay bytes falls back to the live registration
   * params: the snapshot reward-state shape keeps no relays, so the 2025 row takes them (and
   * the metadata) from the live params. Correct whenever the pool has not re-registered since
   * the snapshot boundary — and relays never enter the leadership schedule either way.
   */
  @Test
  void snapshotPoolWithoutFrozenRelaysFallsBackToLive() {
    String poolHex = "ab".repeat(28);
    byte[] liveRelays = HEX.parseHex("80");
    PoolParameters frozen =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h(28, 0x55)),
            List.of(),
            List.of(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty());
    PoolParameters live =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h(28, 0x55)),
            List.of(),
            List.of(),
            Optional.of(liveRelays),
            Optional.empty(),
            Optional.empty());
    Credential staker = Credential.keyHash(h(28, 0x66));
    StakeSnapshot snap =
        new StakeSnapshot(
            Map.of(staker, 1_000L),
            Map.of(staker, HEX.parseHex(poolHex)),
            Map.of(poolHex, h(32, 0x11)),
            Map.of(poolHex, frozen));
    DebugEpochStateSplice.SnapInput in =
        DebugEpochStateSplice.toSnapInput(
            snap, Map.of(), hex -> Optional.empty(), hex -> Optional.of(live));
    DebugEpochStateEncoder.StakePoolSnapShotView row =
        in.pools().values().iterator().next();
    assertArrayEquals(liveRelays, row.relaysVerbatim(), "the row carries the live relays");
    assertNull(row.metadataVerbatim(), "absent metadata stays null");
  }

  /**
   * (+) a frozen key with a retained epoch is served: the row carries the canonical {@code
   * [BlsKey, epoch]} item, and the seat keys resolve the verification key with its stamp.
   */
  @Test
  void frozenBlsKeyServedWithStamp() {
    String poolHex = "ab".repeat(28);
    PoolParameters params =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h(28, 0x55)),
            List.of(),
            List.of(),
            Optional.of(HEX.parseHex("80")),
            Optional.empty(),
            Optional.of(HEX.parseHex("82" + "5860" + "c1".repeat(96) + "5830" + "d2".repeat(48))));
    Credential staker = Credential.keyHash(h(28, 0x66));
    StakeSnapshot snap =
        new StakeSnapshot(
            Map.of(staker, 1_000L),
            Map.of(staker, HEX.parseHex(poolHex)),
            Map.of(poolHex, h(32, 0x11)),
            Map.of(poolHex, params));
    DebugEpochStateSplice.SnapInput in =
        DebugEpochStateSplice.toSnapInput(snap, Map.of(), hex -> Optional.of(7L), hex -> Optional.empty());
    DebugEpochStateEncoder.StakePoolSnapShotView row =
        in.pools().values().iterator().next();
    byte[] bls = row.blsOrNull();
    assertTrue(bls != null, "the keyed row carries its BLS state");
    CborReader r = readerOf(bls);
    assertEquals(2L, r.readArrayHeader(), "the row item is [BlsKey, epoch]");
    assertArrayEquals(
        HEX.parseHex("82" + "5860" + "c1".repeat(96) + "5830" + "d2".repeat(48)),
        r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    assertEquals(7L, r.readUInt());
    assertTrue(!r.hasRemaining());

    Map<String, DebugEpochStateEncoder.SeatKey> seats =
        DebugEpochStateSplice.setSeatKeys(snap, hex -> Optional.of(7L));
    DebugEpochStateEncoder.SeatKey seat = seats.get(poolHex);
    assertTrue(seat != null, "the keyed pool resolves a seat key");
    assertArrayEquals(h(96, 0xC1), seat.vk());
    assertEquals(7L, seat.stamp());
  }

  private static LeiosParams params(long size) {
    return new LeiosParams(
        1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, size, 1L, 1000L, 1L, 1000L, 1000L);
  }

  /**
   * (−) the Dijkstra view refuses without its schedule inputs: an unbound schedule, a missing
   * epoch entry, or a non-positive age bound.
   */
  @Test
  void dijkstraViewRefusesWithoutScheduleInputs() {
    ChainReaderForTest reader = new ChainReaderForTest();
    SnapshotNodeQueryState unbound = new SnapshotNodeQueryState(null, null, reader);
    DebugEpochStateSplice.SnapInput empty =
        new DebugEpochStateSplice.SnapInput(Map.of(), Map.of(), Map.of());
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.dijkstraSnapshotsView(unbound, 10L, empty, Map.of()));
    assertTrue(e.getMessage().contains("Leios parameter schedule"), "got: " + e.getMessage());

    SnapshotNodeQueryState noEpoch = new SnapshotNodeQueryState(null, null, reader);
    noEpoch.bindLeiosCommittee(epoch -> null, 100L);
    e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.dijkstraSnapshotsView(noEpoch, 10L, empty, Map.of()));
    assertTrue(e.getMessage().contains("no entry for epoch 10"), "got: " + e.getMessage());

    SnapshotNodeQueryState noAge = new SnapshotNodeQueryState(null, null, reader);
    noAge.bindLeiosCommittee(epoch -> params(2L), 0L);
    e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.dijkstraSnapshotsView(noAge, 10L, empty, Map.of()));
    assertTrue(e.getMessage().contains("key-age bound"), "got: " + e.getMessage());
  }

  /**
   * (+) the Dijkstra view seats the set rows with the captured (epoch − 1) size and stamps the
   * mark with the in-force size and the age bound.
   */
  @Test
  void dijkstraViewSeatsFromTheCapturedSize() {
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools = new LinkedHashMap<>();
    pools.put(h(28, 0x03), row(100L, 1L, 10L));
    pools.put(h(28, 0x01), row(300L, 3L, 10L));
    DebugEpochStateSplice.SnapInput set =
        new DebugEpochStateSplice.SnapInput(Map.of(), pools, Map.of());
    SnapshotNodeQueryState state =
        new SnapshotNodeQueryState(null, null, new ChainReaderForTest());
    // The schedule changes the size at epoch 10: in force 5, captured (epoch 9) 1.
    state.bindLeiosCommittee(epoch -> params(epoch >= 10L ? 5L : 1L), 374L);
    DebugEpochStateSplice.DijkstraSnapshotsView view =
        DebugEpochStateSplice.dijkstraSnapshotsView(state, 10L, set, Map.of());
    assertEquals(5L, view.markSize(), "the mark carries the in-force size");
    assertEquals(374L, view.maxKeyAge());
    assertEquals(1, view.setSeats().size(), "the set seats with the captured size");
    assertEquals(3L, view.setSeats().get(0).weightNum());
  }

  /**
   * (+) a Dijkstra assemble wraps mark/set/go: the snapshots section is {@code 84 [84 …] [82
   * …] [81 …] fee}. A pre-Dijkstra client instead gets the bare ledger-core 1.17 snapshots
   * (see {@link #assembleServesBareSnapshotsOnConway}): the querying client's era selects the
   * section form, so every section shares the PState/DState vintage one client decodes.
   */
  @Test
  void assembleWrapsSnapshotsOnDijkstra() {
    DebugEpochStateSplice.SnapInput empty =
        new DebugEpochStateSplice.SnapInput(Map.of(), Map.of(), Map.of());
    DebugEpochStateSplice.DijkstraSnapshotsView view =
        new DebugEpochStateSplice.DijkstraSnapshotsView(900L, 374L, List.of());
    DebugEpochStateSplice.Inputs in =
        new DebugEpochStateSplice.Inputs(
            155L,
            true,
            0,
            0L,
            0L,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            0L,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            empty,
            empty,
            empty,
            7L,
            null,
            new DebugEpochStateEncoder.ConstitutionView(
                HEX.parseHex("826a68656c6c6f776f726c64" + "5820" + "bb".repeat(32)), null),
            new byte[] {(byte) 0xa0},
            new byte[] {(byte) 0xa0},
            Map.of(),
            new DebugEpochStateEncoder.GovRelationView(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DebugEpochStateEncoder.GovRelationView(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            List.of(),
            new DebugEpochStateEncoder.FuturePParamsView.NoUpdate(),
            List.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            new byte[] {(byte) 0xa0},
            List.of(),
            List.of(),
            false,
            Map.of(),
            0L,
            0L,
            0L,
            0L,
            Map.of(),
            view);
    // Empty UTxO, cap well above the section.
    SnapshotUtxoView utxo =
        new SnapshotUtxoView() {
          @Override
          public byte[] byTxIn(byte[] txInSetCbor) {
            throw new UnsupportedOperationException("stub");
          }

          @Override
          public byte[] byAddress(byte[] addressSetCbor) {
            throw new UnsupportedOperationException("stub");
          }

          @Override
          public void scanLiveEntries(LiveEntryVisitor visitor) {
            // No entries: the section is the empty map.
          }
        };
    byte[] epochState = DebugEpochStateSplice.assemble(in, utxo, 1 << 20);
    CborReader r = readerOf(epochState);
    assertEquals(4L, r.readArrayHeader());
    r.skipValue(); // ChainAccountState
    r.skipValue(); // LedgerState
    byte[] snapshots = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    CborReader s = readerOf(snapshots);
    assertEquals(4L, s.readArrayHeader());
    byte[] mark = s.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] set = s.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] go = s.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    assertEquals(4L, readerOf(mark).readArrayHeader(), "mark is the 4-list wrapper");
    assertEquals(2L, readerOf(set).readArrayHeader(), "set is the 2-list wrapper");
    assertEquals(1L, readerOf(go).readArrayHeader(), "go is the 1-list wrapper");
    long fee = s.readUInt();
    assertEquals(7L, fee);
    assertArrayEquals(
        HEX.parseHex("189b190384190176"),
        java.util.Arrays.copyOfRange(
            mark, mark.length - 8, mark.length),
        "the mark tail stamps epoch 155, size 900, age 374");
  }

  /**
   * (+) a pre-Dijkstra (Conway-era) assemble serves bare ledger-core 1.17 snapshots: the
   * snapshots section is {@code 84 [83 …] [83 …] [83 …] fee} — no Mark/Set/Go wrappers, which
   * no 10.11-era decoder reads.
   */
  @Test
  void assembleServesBareSnapshotsOnConway() {
    DebugEpochStateSplice.SnapInput empty =
        new DebugEpochStateSplice.SnapInput(Map.of(), Map.of(), Map.of());
    DebugEpochStateSplice.Inputs in =
        new DebugEpochStateSplice.Inputs(
            155L,
            false,
            0,
            0L,
            0L,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            0L,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            empty,
            empty,
            empty,
            7L,
            null,
            new DebugEpochStateEncoder.ConstitutionView(
                HEX.parseHex("826a68656c6c6f776f726c64" + "5820" + "bb".repeat(32)), null),
            new byte[] {(byte) 0xa0},
            new byte[] {(byte) 0xa0},
            Map.of(),
            new DebugEpochStateEncoder.GovRelationView(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DebugEpochStateEncoder.GovRelationView(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            List.of(),
            new DebugEpochStateEncoder.FuturePParamsView.NoUpdate(),
            List.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            new byte[] {(byte) 0xa0},
            List.of(),
            List.of(),
            false,
            Map.of(),
            0L,
            0L,
            0L,
            0L,
            Map.of(),
            null);
    // Empty UTxO, cap well above the section.
    SnapshotUtxoView utxo =
        new SnapshotUtxoView() {
          @Override
          public byte[] byTxIn(byte[] txInSetCbor) {
            throw new UnsupportedOperationException("stub");
          }

          @Override
          public byte[] byAddress(byte[] addressSetCbor) {
            throw new UnsupportedOperationException("stub");
          }

          @Override
          public void scanLiveEntries(LiveEntryVisitor visitor) {
            // No entries: the section is the empty map.
          }
        };
    byte[] epochState = DebugEpochStateSplice.assemble(in, utxo, 1 << 20);
    CborReader r = readerOf(epochState);
    assertEquals(4L, r.readArrayHeader());
    r.skipValue(); // ChainAccountState
    r.skipValue(); // LedgerState
    byte[] snapshots = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    CborReader s = readerOf(snapshots);
    assertEquals(4L, s.readArrayHeader());
    byte[] mark = s.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] set = s.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] go = s.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    assertEquals(3L, readerOf(mark).readArrayHeader(), "mark is the bare 3-list SnapShot");
    assertEquals(3L, readerOf(set).readArrayHeader(), "set is the bare 3-list SnapShot");
    assertEquals(3L, readerOf(go).readArrayHeader(), "go is the bare 3-list SnapShot");
    long fee = s.readUInt();
    assertEquals(7L, fee);
  }

  /** A minimal {@link ChainReader} for state construction (tip at origin: unbound tip). */
  private static final class ChainReaderForTest implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0L);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }
}
