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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import org.junit.jupiter.api.Test;

final class LeiosVoteWindowWatchTest {

  private static LeiosParams params(long votePeriodMs) {
    return LeiosParams.fromDijkstraGenesis(
        1000, votePeriodMs, 7000, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
  }

  @Test
  void liveParametersRaiseNothing() {
    LeiosVoteWindowWatch w = new LeiosVoteWindowWatch();
    w.observe(30, params(4000));
    assertFalse(w.differs());
    assertEquals(0, w.differingEpochs());
    assertTrue(w.prometheus().contains("bean_leios_vote_window_param_differs 0"));
  }

  @Test
  void aDifferingEpochIsCountedOnceAndTheGaugeFollowsTheLastEpoch() {
    LeiosVoteWindowWatch w = new LeiosVoteWindowWatch();
    w.observe(31, params(2500));
    w.observe(31, params(2500)); // per-slot calls in one epoch: counted once
    assertTrue(w.differs());
    assertEquals(1, w.differingEpochs());
    w.observe(32, params(2500));
    assertEquals(2, w.differingEpochs());
    w.observe(33, params(4000)); // back to the governed = fixed window
    assertFalse(w.differs());
    assertEquals(2, w.differingEpochs());
    assertTrue(w.prometheus().contains("bean_leios_vote_window_param_differs_epochs_total 2"));
  }
}
