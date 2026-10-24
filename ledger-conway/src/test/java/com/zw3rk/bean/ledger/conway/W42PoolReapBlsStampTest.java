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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * W42-7, port of {@code 9df9f98c} {@code Imp/PoolSpec.hs} "BLS PoolReg" and the shared-VRF case.
 * Below W42 a re-registration still adds {@code currentEpoch + 1}. At W42 {@code registerBlsKey}
 * keeps the epoch when the adopted key equals the active key, and stamps the adoption epoch
 * otherwise.
 */
final class W42PoolReapBlsStampTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL = filled(28, 0xC2);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final long EPOCH = 300L;

  @Test
  void sameKeyReRegistrationKeepsTheOriginalEpoch() {
    LedgerState s = w42();
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    assertEquals(300L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    s.tickEpoch();
    s.tickEpoch();
    register(s, POOL, filled(32, 0x11), withKey(0x01, 999L));
    s.tickEpoch();
    assertEquals(300L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL_HEX, 304L));
    assertArrayEquals(leiosKey(0x01), s.w42BlsStamp(POOL_HEX).orElseThrow().rawKey());
  }

  @Test
  void belowW42TheSameKeyRenewsAtTheNextEpoch() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.tickEpoch();
    s.tickEpoch();
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.tickEpoch();
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty());
    assertEquals(Optional.of(303L), s.leiosKeyStampFor(POOL_HEX, 304L));
  }

  @Test
  void aRotatedKeyRestartsAtTheAdoptionEpoch() {
    LedgerState s = w42();
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.tickEpoch();
    s.tickEpoch();
    register(s, POOL, filled(32, 0x11), withKey(0x02));
    assertArrayEquals(
        leiosKey(0x01),
        s.currentPoolParametersOf(POOL_HEX).orElseThrow().rawLeiosKey().orElseThrow());
    assertEquals(300L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    s.tickEpoch();
    assertArrayEquals(
        leiosKey(0x02),
        s.currentPoolParametersOf(POOL_HEX).orElseThrow().rawLeiosKey().orElseThrow());
    assertEquals(303L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL_HEX, 303L));
    assertEquals(Optional.of(303L), s.leiosKeyStampFor(POOL_HEX, 304L));
  }

  @Test
  void droppingAndRestoringTheKeyInOneEpochDoesNotRenewIt() {
    LedgerState s = w42();
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.tickEpoch();
    s.tickEpoch();
    register(s, POOL, filled(32, 0x11), withKey(0x01).withLeiosKey(Optional.empty()));
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.tickEpoch();
    assertEquals(300L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    assertArrayEquals(leiosKey(0x01), s.w42BlsStamp(POOL_HEX).orElseThrow().rawKey());
  }

  @Test
  void reRegisteringADroppedKeyStartsAFreshLifetime() {
    LedgerState s = w42();
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.tickEpoch();
    s.tickEpoch();
    register(s, POOL, filled(32, 0x11), withKey(0x01).withLeiosKey(Optional.empty()));
    s.tickEpoch();
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty());
    assertTrue(s.currentPoolParametersOf(POOL_HEX).orElseThrow().rawLeiosKey().isEmpty());
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty(), "a re-registration is not active until POOLREAP");
    s.tickEpoch();
    assertEquals(304L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
  }

  /**
   * A and B already share a VRF (the pre-uniqueness shape). A moves away. C still cannot take the
   * key while B holds it, and can once B has moved too. A's own re-registration of the shared key
   * is the occurrence-count rule ({@code W42PoolVrfOccurrenceTest}).
   */
  @Test
  void aSharedVrfStaysTakenWhenOneHolderMovesAway() {
    LedgerState s = w42();
    byte[] shared = filled(32, 0x11);
    byte[] freshA = filled(32, 0x21);
    byte[] freshB = filled(32, 0x22);
    byte[] poolA = filled(28, 0xA1);
    byte[] poolB = filled(28, 0xB1);
    String hexA = HEX.formatHex(poolA);
    String hexB = HEX.formatHex(poolB);
    String sharedHex = HEX.formatHex(shared);
    register(s, poolA, shared, withKey(0x01));
    register(s, poolB, shared, withKey(0x02));
    assertEquals(Optional.of(hexB), s.poolVrfKeyHashOwner(sharedHex, hexA));
    register(s, poolA, freshA, withKey(0x01));
    s.tickEpoch();
    assertEquals(
        Optional.of(hexB), s.poolVrfKeyHashOwner(sharedHex, HEX.formatHex(filled(28, 0xC1))));
    assertArrayEquals(freshA, s.poolVrfKeyHash(hexA).orElseThrow());
    register(s, poolB, freshB, withKey(0x02));
    s.tickEpoch();
    assertTrue(s.poolVrfKeyHashOwner(sharedHex, HEX.formatHex(filled(28, 0xC1))).isEmpty());
    assertArrayEquals(freshB, s.poolVrfKeyHash(hexB).orElseThrow());
  }

  @Test
  void aRestoredPoolKeepsItsVrfVisibleToTheUniquenessCheck() {
    LedgerState live = w42();
    byte[] vrf = filled(32, 0x44);
    register(live, POOL, vrf, withKey(0x01));
    LedgerState restored = new LedgerState();
    restored.setLeiosPrototype(LeiosPrototype.W42);
    restored.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(live.snapshot())));
    assertEquals(
        Optional.of(POOL_HEX),
        restored.poolVrfKeyHashOwner(HEX.formatHex(vrf), HEX.formatHex(filled(28, 0xEE))));
    assertEquals(300L, restored.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
  }

  @Test
  void v14RoundTripsTheStampAndANonW42CheckpointStaysBelowV14() {
    LedgerState live = w42();
    register(live, POOL, filled(32, 0x11), withKey(0x01));
    byte[] v14 = LedgerStateCheckpointCodec.encode(live.snapshot());
    assertEquals(14, versionOf(v14));
    assertEquals(28L, arityOf(v14));
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(v14));
    assertArrayEquals(leiosKey(0x01), restored.w42BlsStamp(POOL_HEX).orElseThrow().rawKey());
    assertEquals(300L, restored.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    assertEquals(Optional.of(300L), restored.leiosKeyStampFor(POOL_HEX, 302L));
    assertArrayEquals(v14, LedgerStateCheckpointCodec.encode(restored.snapshot()));

    LedgerState preW42 = seeded(LeiosPrototype.NONE);
    register(preW42, POOL, filled(32, 0x11), withKey(0x01));
    byte[] older = LedgerStateCheckpointCodec.encode(preW42.snapshot());
    assertTrue(versionOf(older) < 14, "a pre-W42 stamp set stays on the pre-v14 layout");
    LedgerState loaded = new LedgerState();
    loaded.restore(LedgerStateCheckpointCodec.decode(older));
    assertTrue(loaded.w42BlsStamp(POOL_HEX).isEmpty());
    assertEquals(Optional.of(300L), loaded.leiosKeyStampFor(POOL_HEX, 302L));
  }

  @Test
  void rollingBackTheAdoptingBlockRestoresThePreviousStamp() {
    LedgerState s = w42();
    s.enableJournal(8);
    s.beginBlock(new LedgerPoint(1, filled(32, 0x01)));
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    s.commitBlock();
    s.tickEpoch();
    s.tickEpoch();
    s.beginBlock(new LedgerPoint(2, filled(32, 0x02)));
    register(s, POOL, filled(32, 0x11), withKey(0x02));
    s.commitBlock();
    s.beginBlock(new LedgerPoint(3, filled(32, 0x03)));
    s.tickEpoch();
    assertEquals(303L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    s.rollbackTo(new LedgerPoint(2, filled(32, 0x02)));
    assertEquals(300L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    assertArrayEquals(
        leiosKey(0x01),
        s.currentPoolParametersOf(POOL_HEX).orElseThrow().rawLeiosKey().orElseThrow());
  }

  /**
   * W42-7-N1: a same-key adoption with no live stamp and no historical floor leaves the stamp
   * unknown. {@code orElse(epoch)} would have written the POOLREAP epoch.
   */
  @Test
  void aSameKeyAdoptionDoesNotInventAStampWhenNoneExists() {
    LedgerState s = w42();
    byte[] vrf = filled(32, 0x11);
    PoolParameters params = withKey(0x01);
    s.seedPoolVrfKeys(Map.of(POOL_HEX, vrf));
    s.seedCurrentPoolParams(Map.of(POOL_HEX, params));
    s.seedFutureStakePools(Map.of(POOL_HEX, new FutureStakePool(vrf, params)));
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty());
    assertTrue(s.leiosKeyStampFor(POOL_HEX, EPOCH + 2).isEmpty());
    s.tickEpoch();
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty());
    assertTrue(s.leiosKeyStampFor(POOL_HEX, EPOCH + 2).isEmpty());
  }

  /**
   * W42-7-N1: a same-key adoption with no live stamp copies the epoch-set floor. The adoption epoch
   * is the POOLREAP epoch, and the live stamp stays the historical one.
   */
  @Test
  void aSameKeyAdoptionKeepsAHistoricalStamp() {
    LedgerState s = seeded(LeiosPrototype.NONE);
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL_HEX, EPOCH + 2));
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty());
    s.setLeiosPrototype(LeiosPrototype.W42);
    register(s, POOL, filled(32, 0x11), withKey(0x01));
    assertTrue(s.w42BlsStamp(POOL_HEX).isEmpty());
    s.tickEpoch();
    assertEquals(300L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
  }

  private static LedgerState w42() {
    return seeded(LeiosPrototype.W42);
  }

  private static LedgerState seeded(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, EPOCH);
    return s;
  }

  private static void register(LedgerState s, byte[] pool, byte[] vrf, PoolParameters params) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(pool, vrf, params)),
            List.of()));
  }

  private static PoolParameters withKey(int b) {
    return withKey(b, 340L);
  }

  private static PoolParameters withKey(int b, long cost) {
    return new PoolParameters(
            1_000L, cost, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(Optional.of(leiosKey(b)));
  }

  private static byte[] leiosKey(int b) {
    return PoolParameters.encodeLeiosKey(filled(96, b), filled(48, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static int versionOf(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    r.readTextString();
    return Math.toIntExact(r.readUInt());
  }

  private static long arityOf(byte[] cbor) {
    return new CborReader(MemorySegment.ofArray(cbor)).readArrayHeader();
  }
}
