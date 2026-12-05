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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.PULSER_WAITS_THROUGH;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.delegation;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.deregistration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.key;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.poolRegistration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.registration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.rewardOf;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * T3: the reward pulser state of a fold from genesis ({@link LedgerAccountingRewardPulser}) through
 * a checkpoint, a rollback and its own codec, and the refusal of a provider checkpoint written
 * without it. The rules are cited at {@link
 * Regression_t3_rewards_before_babbage_read_the_registrations_at_the_pulser_start}.
 */
final class LedgerAccountingRewardPulserTest {

  private static final byte[] POOL = PreBabbageRewardChain.bytes(28, 0xA1);
  private static final Credential OWNER = key(0x11);
  private static final Credential DELEGATOR = key(0x12);
  private static final Credential REWARD_ACCOUNT = key(0x13);
  private static final long STAKE = 1_000_000_000_000L;

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /**
   * Protocol version 3. The pool and the delegator from epoch 0, a block of the pool in epoch 2,
   * and the delegator's deregistration before the pulser start of epoch 3.
   */
  private static PreBabbageRewardChain delegatorGoneBeforeTheStart() {
    PreBabbageRewardChain chain = new PreBabbageRewardChain(3);
    chain.block(
        0L,
        10L,
        null,
        chain.tx(
            DELEGATOR,
            STAKE,
            registration(REWARD_ACCOUNT),
            registration(DELEGATOR),
            poolRegistration(POOL, REWARD_ACCOUNT, OWNER),
            delegation(DELEGATOR, POOL)));
    chain.block(1L, 10L, null);
    chain.block(2L, 14L, POOL); // a block made: not an overlay slot under the fixture's d
    chain.block(3L, 10L, null, chain.tx(null, 0L, deregistration(DELEGATOR)));
    return chain;
  }

  /**
   * The pulser starts at a block that registers the delegator again; returns that fold's boundary.
   */
  private static LedgerAccountingProvider.BoundaryResult startAndBoundary(
      PreBabbageRewardChain chain, boolean restartBetween) {
    chain.block(3L, PULSER_WAITS_THROUGH + 1L, null, chain.tx(null, 0L, registration(DELEGATOR)));
    if (restartBetween) {
      chain.restartFromCheckpoint();
    }
    return chain.block(4L, 10L, null).boundaries().getFirst();
  }

  @Test
  void aCheckpointBetweenThePulserStartAndTheBoundaryKeepsItsRegistrations() {
    PreBabbageRewardChain straight = delegatorGoneBeforeTheStart();
    LedgerAccountingProvider.BoundaryResult expected = startAndBoundary(straight, false);
    PreBabbageRewardChain restarted = delegatorGoneBeforeTheStart();
    LedgerAccountingProvider.BoundaryResult actual = startAndBoundary(restarted, true);

    assertEquals(Optional.empty(), rewardOf(actual, DELEGATOR), "the restored pulser kept T3");
    assertEquals(expected.rewardDeltas(), actual.rewardDeltas());
    assertEquals(
        straight.provider().state().pots(), restarted.provider().state().pots(), "same pots");
    assertArrayEquals(straight.provider().checkpoint(), restarted.provider().checkpoint());
  }

  @Test
  void aRollbackAcrossThePulserStartTakesItsRegistrationsBack() {
    PreBabbageRewardChain chain = delegatorGoneBeforeTheStart();
    LedgerAccountingProvider.Frontier beforeTheStart = chain.frontier();
    chain.block(3L, PULSER_WAITS_THROUGH + 1L, null);

    chain.rollbackTo(beforeTheStart);
    chain.block(3L, 20L, null, chain.tx(null, 0L, registration(DELEGATOR)));
    chain.block(3L, PULSER_WAITS_THROUGH + 1L, null);
    LedgerAccountingProvider.BoundaryResult boundary =
        chain.block(4L, 10L, null).boundaries().getFirst();

    long member = rewardOf(boundary, DELEGATOR).orElseThrow();
    assertTrue(member > 0L, "registered again before the start the pulser read after the rollback");
    assertEquals(member, chain.account(DELEGATOR).rewards());
  }

  @Test
  void aProviderCheckpointOfFormat3IsRefusedWithARefold() {
    PreBabbageRewardChain chain = delegatorGoneBeforeTheStart();
    byte[] checkpoint = chain.provider().checkpoint();
    CborReader reader = new CborReader(MemorySegment.ofArray(checkpoint));
    reader.readArrayHeader();
    reader.readTextString();
    int versionOffset = Math.toIntExact(reader.position());
    assertEquals(4, checkpoint[versionOffset], "the current format");
    checkpoint[versionOffset] = 3;

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> LedgerAccountingProvider.restore(chain.provider().state().chain(), checkpoint));
    assertTrue(refused.getMessage().startsWith("accounting provider checkpoint format 3 is not"));
    assertTrue(refused.getMessage().contains("a refold follows"));
  }

  @Test
  void thePulserStateRoundTripsAndAnythingItDoesNotWriteIsRefused() {
    LedgerAccountingRewardPulser fresh =
        LedgerAccountingRewardPulser.fromGenesis(
            LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE).shelleyJson(),
            SCHEDULE,
            2);
    LedgerAccountingRewardPulser started = fresh.started(Set.of(DELEGATOR, OWNER, REWARD_ACCOUNT));

    for (LedgerAccountingRewardPulser state : new LedgerAccountingRewardPulser[] {fresh, started}) {
      LedgerAccountingRewardPulser decoded = LedgerAccountingRewardPulser.decode(state.encode());
      assertArrayEquals(state.encode(), decoded.encode());
      assertEquals(state.rewardedMajor(), decoded.rewardedMajor());
      assertEquals(state.registeredAtStart(), decoded.registeredAtStart());
    }
    assertNull(fresh.registeredAtStart());
    assertNull(started.nextEpoch(3).registeredAtStart(), "a new epoch's pulser has not started");

    byte[] trailing = java.util.Arrays.copyOf(started.encode(), started.encode().length + 1);
    assertThrows(IllegalStateException.class, () -> LedgerAccountingRewardPulser.decode(trailing));
    assertThrows(
        IllegalArgumentException.class,
        () -> started.nextEpoch(7).started(Set.of(DELEGATOR)),
        "from major 7 no registration set is held");
  }

  /**
   * Mainnet's k waits 2160 * 4 / 0.05 = 172 800 slots, the test chain's 800;
   * a coefficient that does not divide rounds up ({@code ceiling}, {@code
   * Shelley/StabilityWindow.hs:32-35}).
   */
  @Test
  void theWindowIsTheCeilingOfFourKOverF() {
    assertEquals(
        172_800L,
        LedgerAccountingRewardPulser.randomnessStabilisationWindow(2160, Ratio.of(1, 20)));
    assertEquals(
        800L, LedgerAccountingRewardPulser.randomnessStabilisationWindow(10, Ratio.of(1, 20)));
    assertEquals(
        10L, LedgerAccountingRewardPulser.randomnessStabilisationWindow(1, Ratio.of(3, 7)));
    assertEquals(4L, LedgerAccountingRewardPulser.randomnessStabilisationWindow(1, Ratio.ONE));
  }
}
