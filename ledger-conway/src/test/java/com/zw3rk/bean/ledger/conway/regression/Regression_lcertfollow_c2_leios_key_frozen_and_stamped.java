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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * L-CERTFOLLOW C2 (the crypto review): the {@code leios_key} a committee is keyed from is the one
 * FROZEN into the snapshot that seats it, stamped with the epoch its registration took effect — not
 * the live registration.
 *
 * <p>Upstream (cardano-ledger {@code d93c6546}): {@code mkStakePoolState epochNo} stamps {@code
 * spsBlsKey = BlsKeyState key epochNo} with the epoch the parameters take effect — the current
 * epoch for a new registration ({@code Dijkstra/Rules/Pool.hs:150}), the next for a
 * re-registration, activated by POOLREAP ({@code Shelley/Rules/PoolReap.hs:158}). SNAP freezes the
 * pool state into the mark ({@code leiosCandidates}), and {@code mkSetSnapShot} seats the committee
 * from it one boundary later, dropping keys with {@code epoch >= bksRegisteredIn + maxKeyAge}.
 *
 * <p>Before the fix bean joined the LIVE {@code currentPoolParametersOf(...).rawLeiosKey()}, with
 * no stamp: a rotated key was used up to two epochs before the network used it, the old key was
 * forgotten while the network still used it, and nothing could expire.
 */
final class Regression_lcertfollow_c2_leios_key_frozen_and_stamped {

  private static final long SEED_EPOCH = 300L;
  private static final byte[] POOL = filled(28, 0xC2);
  private static final String POOL_HEX = java.util.HexFormat.of().formatHex(POOL);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] leiosKey(int b) {
    return PoolParameters.encodeLeiosKey(filled(96, b), filled(48, b));
  }

  private static PoolParameters withKey(int b) {
    return new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(Optional.of(leiosKey(b)));
  }

  private static void register(LedgerState s, PoolParameters params) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0xEA), params)),
            List.of()));
  }

  private static Optional<byte[]> frozenKey(LedgerState s) {
    LedgerState.FrozenPoolParams f = s.setSnapshotPoolParametersOf(POOL_HEX);
    assertTrue(f.frozen(), "the set snapshot carries frozen pool parameters");
    return f.params().flatMap(PoolParameters::rawLeiosKey);
  }

  private static LedgerState seeded() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.NONE);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    return s;
  }

  /**
   * (+/−) A rotation. K1 registered in 300 seats committees from 302; K2 re-registered in 302 takes
   * effect in 303 and seats committees from 304. In 302 and 303 the live registration already says
   * K2, but the committee must still be keyed with K1.
   */
  @Test
  void aRotatedKeyIsSeenWhenTheNetworkSeesItAndTheOldKeyUntilThen() {
    LedgerState s = seeded();
    register(s, withKey(0x01)); // new registration in 300: stamped 300
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL_HEX, 302));

    s.tickEpoch(); // → 301: mark(301) carries K1
    s.tickEpoch(); // → 302: set = mark(301) → K1
    assertArrayEquals(leiosKey(0x01), frozenKey(s).orElseThrow(), "302's committee: K1");

    register(s, withKey(0x02)); // re-registration in 302: takes effect (stamped) 303
    assertArrayEquals(
        leiosKey(0x01),
        s.currentPoolParametersOf(POOL_HEX).orElseThrow().rawLeiosKey().orElseThrow(),
        "a re-registration is staged until POOLREAP: the live registration still says K1");
    assertArrayEquals(
        leiosKey(0x01), frozenKey(s).orElseThrow(), "but 302's committee is still keyed K1");
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL_HEX, 302), "and stamped 300");

    s.tickEpoch(); // → 303: set = mark(302), frozen before the re-registration
    assertArrayEquals(
        leiosKey(0x02),
        s.currentPoolParametersOf(POOL_HEX).orElseThrow().rawLeiosKey().orElseThrow(),
        "POOLREAP activated K2: the live registration says K2 — the source the old join read");
    assertArrayEquals(leiosKey(0x01), frozenKey(s).orElseThrow(), "303's committee: still K1");
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL_HEX, 303));

    s.tickEpoch(); // → 304: set = mark(303) → K2
    assertArrayEquals(leiosKey(0x02), frozenKey(s).orElseThrow(), "304's committee: K2");
    assertEquals(Optional.of(303L), s.leiosKeyStampFor(POOL_HEX, 304), "stamped 303");
  }

  /** (−) A re-registration WITHOUT a key un-keys the pool, but only from the frozen snapshot on. */
  @Test
  void aKeylessReRegistrationUnkeysOnlyWhenFrozen() {
    LedgerState s = seeded();
    register(s, withKey(0x01));
    s.tickEpoch();
    s.tickEpoch(); // 302: K1
    register(s, withKey(0x01).withLeiosKey(Optional.empty()));
    s.tickEpoch(); // 303: still K1
    assertTrue(frozenKey(s).isPresent());
    s.tickEpoch(); // 304: keyless
    assertFalse(frozenKey(s).isPresent(), "the keyless re-registration reached the committee");
  }

  /** Unknown until a registration is folded: a restored or seeded state has no stamp. */
  @Test
  void noFoldedRegistrationMeansAnUnknownStamp() {
    LedgerState s = seeded();
    assertEquals(Optional.empty(), s.leiosKeyStampFor(POOL_HEX, 302));
  }
}
