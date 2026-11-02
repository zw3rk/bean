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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosVoteTiming;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The vote-window override: default off (the governed window), and reported when it differs. */
final class LeiosVoteWindowWatchTest {

  private static final LeiosVoteTiming LIVE = new LeiosVoteTiming(3_000, 4_000);
  private static final LeiosVoteTiming F7 = new LeiosVoteTiming(3_000, 1_100);

  private static LeiosVoteWindowWatch fromProps(Map<String, String> props) {
    return LeiosVoteWindowWatch.fromProperties(props::get);
  }

  /** (+) No property: the governed timing is voted by, and nothing is reported. */
  @Test
  void byDefaultTheGovernedWindowIsUsedAndNothingIsRaised() {
    LeiosVoteWindowWatch w = fromProps(Map.of());
    assertFalse(w.overridden());
    assertSame(F7, w.effective(F7));
    w.observe(30, LIVE);
    w.observe(31, F7);
    assertFalse(w.differs());
    assertEquals(0, w.differingEpochs());
    assertTrue(w.prometheus().contains("bean_leios_vote_window_param_differs 0"));
    assertTrue(w.describe().contains("governed"));
  }

  /** (+) Pinning both ends restores the rc-2026w43 window against a governed F7 window. */
  @Test
  void pinningBothEndsOverridesTheGovernedWindow() {
    LeiosVoteWindowWatch w =
        fromProps(
            Map.of(
                LeiosVoteWindowWatch.OPENS_PROPERTY, "3000",
                LeiosVoteWindowWatch.WINDOW_PROPERTY, "4000"));
    assertTrue(w.overridden());
    assertEquals(LIVE, w.effective(F7));
    assertSame(LIVE, w.effective(LIVE), "equal to the governed one: no difference");
    assertTrue(w.describe().contains("OVERRIDE"));
  }

  /** (+) Pinning one end leaves the other governed. */
  @Test
  void pinningOneEndKeepsTheOtherGoverned() {
    LeiosVoteWindowWatch w = new LeiosVoteWindowWatch(OptionalLong.empty(), OptionalLong.of(4_999));
    assertEquals(new LeiosVoteTiming(3_000, 4_999), w.effective(LIVE));
    assertEquals(new LeiosVoteTiming(4_500, 4_999), w.effective(new LeiosVoteTiming(4_500, 4_000)));
  }

  /** (−) An opening before the governed 3·key40 is not used: the override can only delay it. */
  @Test
  void anEarlyOpeningIsNeverUsed() {
    LeiosVoteWindowWatch early =
        new LeiosVoteWindowWatch(OptionalLong.of(1_000), OptionalLong.empty());
    assertEquals(LIVE, early.effective(LIVE));
    LeiosVoteWindowWatch late =
        new LeiosVoteWindowWatch(OptionalLong.of(3_500), OptionalLong.empty());
    assertEquals(new LeiosVoteTiming(3_500, 4_000), late.effective(LIVE));
  }

  /** (−) A malformed or negative value refuses the boot rather than being ignored. */
  @Test
  void aBadValueIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> fromProps(Map.of(LeiosVoteWindowWatch.WINDOW_PROPERTY, "4s")));
    assertThrows(
        IllegalArgumentException.class,
        () -> fromProps(Map.of(LeiosVoteWindowWatch.OPENS_PROPERTY, "-1")));
  }

  /** (−) L1: a value above the Milliseconds32 range is refused at parse time, not on every tick. */
  @Test
  void anOversizedValueIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> fromProps(Map.of(LeiosVoteWindowWatch.OPENS_PROPERTY, "9223372036854775000")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeiosVoteWindowWatch(
                OptionalLong.empty(), OptionalLong.of(LeiosVoteWindowWatch.MAX_OVERRIDE_MS + 1)));
    LeiosVoteWindowWatch max =
        new LeiosVoteWindowWatch(
            OptionalLong.of(LeiosVoteWindowWatch.MAX_OVERRIDE_MS),
            OptionalLong.of(LeiosVoteWindowWatch.MAX_OVERRIDE_MS));
    LeiosVoteTiming used = max.effective(LIVE);
    assertTrue(used.within(1_792_281_600_000L, 1_792_281_600_000L + used.voteOpensMs()));
  }

  /** An unused early opening (nothing else pinned) is still reported once per epoch. */
  @Test
  void anUnusedEarlyOpeningIsReportedOncePerEpoch() {
    LeiosVoteWindowWatch w = new LeiosVoteWindowWatch(OptionalLong.of(1_000), OptionalLong.empty());
    w.observe(40, LIVE);
    w.observe(40, LIVE);
    assertEquals(1, w.earlyOpeningRefusedEpochs());
    assertFalse(w.differs(), "the governed window is what bean votes by");
    assertEquals(0, w.differingEpochs());
    w.observe(41, LIVE);
    assertEquals(2, w.earlyOpeningRefusedEpochs());
    // (−) an opening at or after 3·key40 is used, so it is not this report
    LeiosVoteWindowWatch late =
        new LeiosVoteWindowWatch(OptionalLong.of(3_000), OptionalLong.empty());
    late.observe(40, LIVE);
    assertEquals(0, late.earlyOpeningRefusedEpochs());
  }

  @Test
  void aDifferingEpochIsCountedOnceAndTheGaugeFollowsTheLastEpoch() {
    LeiosVoteWindowWatch w = new LeiosVoteWindowWatch(OptionalLong.empty(), OptionalLong.of(4_000));
    w.observe(31, F7);
    w.observe(31, F7); // per-slot calls in one epoch: counted once
    assertTrue(w.differs());
    assertEquals(1, w.differingEpochs());
    w.observe(32, F7);
    assertEquals(2, w.differingEpochs());
    w.observe(33, LIVE); // the governed window equals the pinned one again
    assertFalse(w.differs());
    assertEquals(2, w.differingEpochs());
    assertTrue(w.prometheus().contains("bean_leios_vote_window_param_differs_epochs_total 2"));
  }
}
