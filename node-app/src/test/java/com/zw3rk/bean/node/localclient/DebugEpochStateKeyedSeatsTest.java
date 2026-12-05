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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * R4/C: BLS key registration-epoch retention for keyed set pools. A frozen key rides its
 * freeze-relative stamp (upstream {@code BlsKeyState}); a key honoured for {@code maxKeyAge}
 * epochs seats with its verification key, an aged-out key seats keyless with the pool still
 * seated, and a key with no retained epoch refuses fail-closed.
 */
final class DebugEpochStateKeyedSeatsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] VK = h(96, 0xC1);
  private static final byte[] POP = h(48, 0xD2);

  private static PoolParameters keyedParams() {
    byte[] keyItem =
        new CborWriter().writeArrayHeader(2).writeBytes(VK).writeBytes(POP).toByteArray();
    return new PoolParameters(
        1_000_000L,
        340L,
        Ratio.of(1L, 50L),
        Credential.keyHash(h(28, 0x55)),
        List.of(),
        List.of(),
        Optional.of(HEX.parseHex("80")),
        Optional.empty(),
        Optional.of(keyItem));
  }

  private static DebugEpochStateEncoder.StakePoolSnapShotView keyedRow(long stake, byte[] bls) {
    return new DebugEpochStateEncoder.StakePoolSnapShotView(
        stake,
        1L,
        10L,
        List.of(),
        0L,
        h(32, 0x11),
        bls,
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

  private static DebugEpochStateEncoder.StakePoolSnapShotView keylessRow(long stake) {
    return keyedRow(stake, null);
  }

  /** (+) the state item is the canonical {@code [BlsKey, epoch]} pair. */
  @Test
  void blsStateItemIsKeyPlusEpoch() {
    byte[] item = DebugEpochStateSplice.encodeBlsStateItem(VK, POP, 7L);
    CborReader r = new CborReader(MemorySegment.ofArray(item));
    assertEquals(2L, r.readArrayHeader());
    assertArrayEquals(
        new CborWriter().writeArrayHeader(2).writeBytes(VK).writeBytes(POP).toByteArray(),
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(7L, r.readUInt());
    assertTrue(!r.hasRemaining());
  }

  /** (−) short halves refuse instead of encoding a malformed key. */
  @Test
  void shortKeyHalvesRefuse() {
    assertThrows(
        DebugEpochStateSplice.Unservable.class,
        () -> DebugEpochStateSplice.encodeBlsKeyItem(h(95, 0xC1), POP));
    assertThrows(
        DebugEpochStateSplice.Unservable.class,
        () -> DebugEpochStateSplice.encodeBlsKeyItem(VK, h(47, 0xD2)));
  }

  /** (+) a honoured key seats with its verification key. */
  @Test
  void honouredKeySeatsWithKey() {
    byte[] poolId = h(28, 0x01);
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools = new LinkedHashMap<>();
    pools.put(
        poolId,
        keyedRow(300L, DebugEpochStateSplice.encodeBlsStateItem(VK, POP, 7L)));
    Map<String, DebugEpochStateEncoder.SeatKey> keys =
        Map.of(HEX.formatHex(poolId), new DebugEpochStateEncoder.SeatKey(VK.clone(), 7L));
    List<DebugEpochStateEncoder.LeiosSeatView> seats =
        DebugEpochStateEncoder.selectSnapshotSeats(pools, 1L, keys, 10L, 5L);
    assertEquals(1, seats.size());
    assertArrayEquals(VK, seats.get(0).verificationKeyOrNull());
  }

  /** (+) an aged-out key seats keyless with the pool still seated. */
  @Test
  void agedOutKeySeatsKeyless() {
    byte[] poolId = h(28, 0x01);
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools = new LinkedHashMap<>();
    pools.put(
        poolId,
        keyedRow(300L, DebugEpochStateSplice.encodeBlsStateItem(VK, POP, 5L)));
    Map<String, DebugEpochStateEncoder.SeatKey> keys =
        Map.of(HEX.formatHex(poolId), new DebugEpochStateEncoder.SeatKey(VK.clone(), 5L));
    // Age 10 − 5 = 5 is not < maxKeyAge 5: the key is spent, the pool stays seated keyless.
    List<DebugEpochStateEncoder.LeiosSeatView> seats =
        DebugEpochStateEncoder.selectSnapshotSeats(pools, 1L, keys, 10L, 5L);
    assertEquals(1, seats.size(), "an aged-out pool stays seated");
    assertTrue(seats.get(0).verificationKeyOrNull() == null, "an aged-out key seats keyless");
    // One epoch younger honours the key.
    Map<String, DebugEpochStateEncoder.SeatKey> younger =
        Map.of(HEX.formatHex(poolId), new DebugEpochStateEncoder.SeatKey(VK.clone(), 6L));
    List<DebugEpochStateEncoder.LeiosSeatView> honoured =
        DebugEpochStateEncoder.selectSnapshotSeats(
            pools, 1L, younger, 10L, 5L);
    assertArrayEquals(VK, honoured.get(0).verificationKeyOrNull());
  }

  /** (−) a keyed row with no retained stamp entry refuses instead of seating un-aged. */
  @Test
  void keyedRowWithoutSeatKeyRefuses() {
    byte[] poolId = h(28, 0x01);
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools = new LinkedHashMap<>();
    pools.put(
        poolId, keyedRow(300L, DebugEpochStateSplice.encodeBlsStateItem(VK, POP, 7L)));
    assertThrows(
        IllegalArgumentException.class,
        () -> DebugEpochStateEncoder.selectSnapshotSeats(pools, 1L, Map.of(), 10L, 5L));
  }

  /** (+) keyless rows seat keyless beside keyed ones, stake-descending. */
  @Test
  void mixedKeyedAndKeylessOrdering() {
    byte[] keyedId = h(28, 0x02);
    byte[] plainId = h(28, 0x01);
    Map<byte[], DebugEpochStateEncoder.StakePoolSnapShotView> pools = new LinkedHashMap<>();
    pools.put(keyedId, keyedRow(300L, DebugEpochStateSplice.encodeBlsStateItem(VK, POP, 7L)));
    pools.put(plainId, keylessRow(300L));
    Map<String, DebugEpochStateEncoder.SeatKey> keys =
        Map.of(HEX.formatHex(keyedId), new DebugEpochStateEncoder.SeatKey(VK.clone(), 7L));
    List<DebugEpochStateEncoder.LeiosSeatView> seats =
        DebugEpochStateEncoder.selectSnapshotSeats(pools, 2L, keys, 10L, 5L);
    assertEquals(2, seats.size());
    // Equal stake: pool id ascending — 0x01 (keyless) first, 0x02 (keyed) second.
    assertTrue(seats.get(0).verificationKeyOrNull() == null);
    assertArrayEquals(VK, seats.get(1).verificationKeyOrNull());
  }

  /**
   * (−) a snapshot whose params lack a key the live fold holds with a stamp at or before this
   * freeze refuses: the frozen row would silently drop a key that existed at freeze time.
   */
  @Test
  void liveKeyWithFrozenGapRefuses() {
    String poolHex = "ab".repeat(28);
    PoolParameters keyless =
        new PoolParameters(
            1_000_000L,
            340L,
            Ratio.of(1L, 50L),
            Credential.keyHash(h(28, 0x55)),
            List.of(),
            List.of(),
            Optional.of(HEX.parseHex("80")),
            Optional.empty(),
            Optional.empty());
    Credential staker = Credential.keyHash(h(28, 0x66));
    StakeSnapshot snap =
        new StakeSnapshot(
            Map.of(staker, 1_000L),
            Map.of(staker, HEX.parseHex(poolHex)),
            Map.of(poolHex, h(32, 0x11)),
            Map.of(poolHex, keyless));
    Map<String, LedgerState.LeiosKeyState> live =
        Map.of(poolHex, new LedgerState.LeiosKeyState(VK, POP, 3L));
    DebugEpochStateSplice.Unservable e =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.toSnapInput(snap, live, hex -> Optional.of(3L), hex -> Optional.empty()));
    assertTrue(
        e.getMessage().contains("lack the frozen BLS key"), "got: " + e.getMessage());
  }

  /**
   * (+) a genuinely post-freeze registration serves keyless: the live key has no stamp at or
   * before the freeze, so the frozen row is honestly keyless.
   */
  @Test
  void postFreezeRegistrationServesKeyless() {
    String poolHex = "ab".repeat(28);
    PoolParameters keyless =
        new PoolParameters(
            1_000_000L,
            340L,
            Ratio.of(1L, 50L),
            Credential.keyHash(h(28, 0x55)),
            List.of(),
            List.of(),
            Optional.of(HEX.parseHex("80")),
            Optional.empty(),
            Optional.empty());
    Credential staker = Credential.keyHash(h(28, 0x66));
    StakeSnapshot snap =
        new StakeSnapshot(
            Map.of(staker, 1_000L),
            Map.of(staker, HEX.parseHex(poolHex)),
            Map.of(poolHex, h(32, 0x11)),
            Map.of(poolHex, keyless));
    Map<String, LedgerState.LeiosKeyState> live =
        Map.of(poolHex, new LedgerState.LeiosKeyState(VK, POP, 9L));
    DebugEpochStateSplice.SnapInput in =
        DebugEpochStateSplice.toSnapInput(snap, live, hex -> Optional.empty(), hex -> Optional.empty());
    assertTrue(
        in.pools().values().iterator().next().blsOrNull() == null,
        "a post-freeze key leaves the frozen row keyless");
  }

  /** (+) future rows carry the canonical key item (params carry no epoch). */
  @Test
  void futureRowCarriesKeyItem() {
    byte[] item = DebugEpochStateSplice.futureBlsKeyItem(keyedParams(), "ab".repeat(28), true);
    assertArrayEquals(
        new CborWriter().writeArrayHeader(2).writeBytes(VK).writeBytes(POP).toByteArray(),
        item);
  }

  /** (−) a keyed future row on a non-Dijkstra serve refuses (the flat form has no key slot). */
  @Test
  void futureKeyOnConwayRefuses() {
    assertThrows(
        DebugEpochStateSplice.Unservable.class,
        () -> DebugEpochStateSplice.futureBlsKeyItem(keyedParams(), "ab".repeat(28), false));
  }
}
