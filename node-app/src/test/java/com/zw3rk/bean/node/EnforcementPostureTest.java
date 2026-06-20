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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The startup enforcement-posture banner tells the truth per layer × path (HE-A3 / HE-E2). */
final class EnforcementPostureTest {

  @Test
  void monitorModeSinglePeerIsHonestlyReported() {
    String b = EnforcementPosture.banner(false, false, 0);
    assertTrue(b.contains("single-peer"), "topology is single-peer");
    assertTrue(b.contains("recommended enforcing topology"), "nudges to multi-peer");
    assertTrue(b.contains("header   : single-peer monitor"), "single-peer header is monitor");
    assertTrue(b.contains("phase-1  : follow monitor"), "phase-1 follow is monitor");
    assertTrue(b.contains("does not reject"), "monitor mode says it does not reject");
    // Phase-2 is monitor-only regardless of the flag — the is_valid trust point (HE-C6).
    assertTrue(b.contains("phase-2  : follow MONITOR-only (trusts is_valid)"));
  }

  @Test
  void enforceModeMultiPeerIsHonestlyReported() {
    String b = EnforcementPosture.banner(true, true, 5);
    assertTrue(b.contains("multi-peer (5 peers)"), "topology names the peer count");
    assertFalse(b.contains("recommended enforcing topology"), "no nudge when already multi-peer");
    assertTrue(
        b.contains("header   : single-peer enforce (halts)  |  multi-peer enforce (de-peers)"));
    assertTrue(b.contains("phase-1  : follow enforce (halts)  |  mempool enforce"));
    // Even in enforce mode, phase-2 on the follow path still trusts is_valid (the honest caveat).
    assertTrue(b.contains("phase-2  : follow MONITOR-only (trusts is_valid)"));
    assertFalse(b.contains("does not reject"), "enforce mode omits the monitor-only note");
  }

  @Test
  void singularPeerIsGrammatical() {
    assertTrue(EnforcementPosture.banner(true, true, 1).contains("multi-peer (1 peer)"));
  }
}
