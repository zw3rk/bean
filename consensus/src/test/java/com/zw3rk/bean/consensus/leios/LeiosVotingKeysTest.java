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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The snapshot discipline a Leios voting key is subject to: two epoch boundaries before it may key
 * a committee seat (cardano-ledger#6047), and an expiry derived from the KES rotation period.
 *
 * <p>The activation delay is the correctness-critical half. Upstream keys the committee from the
 * <em>snapshotted</em> pool distribution, so a registration accepted in epoch {@code e} is
 * committee-visible from epoch {@code e+2}. bean joins the live registration map. Without this
 * filter bean would seat a key up to two epochs early — on musashi's 6-hour epochs, for up to half
 * a day after every registration — and disagree with the network about which seats are keyed and
 * therefore which certificates are valid.
 *
 * <p><b>Red observable:</b> removing the {@code age < ACTIVATION_BOUNDARIES} term makes {@link
 * #aKeyIsNotVisibleInItsRegistrationEpoch} and {@link #aKeyIsStillNotVisibleOneBoundaryLater} pass
 * a key the network has not activated; removing the expiry term makes {@link
 * #anExpiredKeyIsDropped} keep one the network has retired.
 */
final class LeiosVotingKeysTest {

  private static final String POOL = "aa".repeat(28);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LeiosVotingKeys keysRegisteredIn(long epoch, long maxKeyAgeEpochs) {
    return new LeiosVotingKeys(
        Map.of(POOL, new LedgerState.LeiosKeyState(filled(96, 0xBB), filled(48, 0xCC), epoch)),
        maxKeyAgeEpochs);
  }

  /** (-) Registered in epoch 10, it is not yet the committee's — the snapshot has not frozen it. */
  @Test
  void aKeyIsNotVisibleInItsRegistrationEpoch() {
    assertEquals(Optional.empty(), keysRegisteredIn(10, 374).activeFor(POOL, 10));
  }

  /** (-) One boundary later it is in the mark snapshot, not yet in the active committee. */
  @Test
  void aKeyIsStillNotVisibleOneBoundaryLater() {
    assertEquals(Optional.empty(), keysRegisteredIn(10, 374).activeFor(POOL, 11));
  }

  /** (+) Two boundaries later the committee may be keyed with it. */
  @Test
  void aKeyActivatesTwoBoundariesAfterRegistration() {
    Optional<LedgerState.LeiosKeyState> key = keysRegisteredIn(10, 374).activeFor(POOL, 12);
    assertTrue(key.isPresent(), "e+2 is the first epoch the network keys the seat");
    assertEquals(10, key.orElseThrow().registeredEpoch());
  }

  /** (+) And stays visible for the rest of its life. */
  @Test
  void aKeyStaysVisibleUntilItExpires() {
    assertTrue(keysRegisteredIn(10, 374).activeFor(POOL, 383).isPresent(), "age 373 < 374");
  }

  /** (-) At {@code maxKeyAgeEpochs} it is expired and the seat drops to keyless. */
  @Test
  void anExpiredKeyIsDropped() {
    assertEquals(
        Optional.empty(), keysRegisteredIn(10, 374).activeFor(POOL, 384), "age 374 is expired");
  }

  /** (-) An unregistered pool is simply keyless — never an error, never a dropped seat. */
  @Test
  void anUnregisteredPoolIsKeyless() {
    assertEquals(Optional.empty(), keysRegisteredIn(10, 374).activeFor("bb".repeat(28), 12));
    assertEquals(Optional.empty(), LeiosVotingKeys.NONE.activeFor(POOL, 12));
  }

  /**
   * (-) A key whose registration epoch is unknown ({@code -1}, a state seeded before the epoch was)
   * is treated as not-yet-activatable. A wrongly-early seat disagrees with the network; a wrongly
   * keyless one only costs that pool's vote.
   */
  @Test
  void anUnstampedKeyIsNotActivated() {
    LeiosVotingKeys keys =
        new LeiosVotingKeys(
            Map.of(POOL, new LedgerState.LeiosKeyState(filled(96, 0xBB), filled(48, 0xCC), -1)),
            374);
    assertEquals(Optional.empty(), keys.activeFor(POOL, 5_000));
  }

  /**
   * (+) {@code maxKeyAgeEpochs = ceil(maxKESEvolutions * slotsPerKESPeriod / epochLength) + 2}
   * (cardano-ledger#6047). musashi's genesis gives 374 epochs, about 93 days.
   */
  @Test
  void theExpiryBoundIsDerivedFromTheKesGenesisConstants() {
    assertEquals(374, LeiosVotingKeys.maxKeyAgeEpochs(62, 129_600, 21_600), "musashi");
    // Non-exact division rounds UP: 3*10/4 = 7.5 -> 8, +2.
    assertEquals(10, LeiosVotingKeys.maxKeyAgeEpochs(3, 10, 4));
    // Exact division does not gain a spurious epoch: 2*10/4 = 5, +2.
    assertEquals(7, LeiosVotingKeys.maxKeyAgeEpochs(2, 10, 4));
  }

  /** (-) A non-positive genesis constant is a configuration error, not a silent zero. */
  @Test
  void theExpiryBoundRefusesNonPositiveGenesisConstants() {
    assertThrows(IllegalArgumentException.class, () -> LeiosVotingKeys.maxKeyAgeEpochs(0, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> LeiosVotingKeys.maxKeyAgeEpochs(1, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> LeiosVotingKeys.maxKeyAgeEpochs(1, 1, 0));
  }
}
