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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.node.leios.LeiosVoteClosureCheck;
import org.junit.jupiter.api.Test;

/**
 * {@code -Dcardano.bean.leios.vote.validate}: {@code off} -> unwired (no vote-time closure check
 * at all), {@code enforce} -> {@link LeiosVoteClosureCheck.Mode#ENFORCE} (owner-gated), anything
 * else (unset, blank, or a typo) -> {@link LeiosVoteClosureCheck.Mode#MONITOR} — the shipped
 * default that can never reduce participation. A mis-set flag must never fail startup.
 */
final class FullNodeMainVoteValidateModeTest {

  @Test
  void nullIsMonitor() {
    assertEquals(LeiosVoteClosureCheck.Mode.MONITOR, FullNodeMain.voteValidateMode(null));
  }

  @Test
  void blankIsMonitor() {
    assertEquals(LeiosVoteClosureCheck.Mode.MONITOR, FullNodeMain.voteValidateMode("   "));
  }

  @Test
  void monitorIsMonitor() {
    assertEquals(LeiosVoteClosureCheck.Mode.MONITOR, FullNodeMain.voteValidateMode("monitor"));
    assertEquals(LeiosVoteClosureCheck.Mode.MONITOR, FullNodeMain.voteValidateMode("MONITOR"));
  }

  @Test
  void offIsUnwired() {
    assertNull(FullNodeMain.voteValidateMode("off"));
    assertNull(FullNodeMain.voteValidateMode("OFF"));
    assertNull(FullNodeMain.voteValidateMode("  off  "));
  }

  @Test
  void enforceIsEnforce() {
    assertEquals(LeiosVoteClosureCheck.Mode.ENFORCE, FullNodeMain.voteValidateMode("enforce"));
    assertEquals(LeiosVoteClosureCheck.Mode.ENFORCE, FullNodeMain.voteValidateMode("ENFORCE"));
  }

  @Test
  void aTypoFallsBackToMonitorRatherThanFailingStartup() {
    assertEquals(LeiosVoteClosureCheck.Mode.MONITOR, FullNodeMain.voteValidateMode("enforc"));
    assertEquals(LeiosVoteClosureCheck.Mode.MONITOR, FullNodeMain.voteValidateMode("garbage"));
  }
}
