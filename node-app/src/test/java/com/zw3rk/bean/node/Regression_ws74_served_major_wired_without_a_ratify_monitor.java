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

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS74 (WS65 follow-up, finding 1): on a snapshot boot the block validator's protocol major must be
 * the served (enacted) one even when the RATIFY monitor cannot be armed.
 *
 * <p>The served-major supplier used to be installed inside {@code
 * GovernanceBoot.buildRatifyMonitor}, after its early return for a boot without a RATIFY seed, a
 * governance tracker or a ledger-state tracker. Those are fail-soft paths (a snapshot governance
 * seed that does not decode, a σ seed that throws), and on them the node kept following and judging
 * blocks under {@link Phase2Validator#DEFAULT_PROTOCOL_MAJOR} instead of the major the chain has
 * enacted. The major selects the phase-2 cost-model variant and gates several block rules, so that
 * is a different rule set from the network's whenever the enacted major is not 11.
 */
final class Regression_ws74_served_major_wired_without_a_ratify_monitor {

  /** The fixture snapshot's served major ({@code SnapshotBootFixture} index 12 = [10, 0]). */
  private static final int SERVED_MAJOR = 10;

  private static SnapshotNodeQueryState served(Path dir) throws IOException {
    Path state = dir.resolve("state");
    SnapshotBootFixture.writeState(state);
    return new SnapshotNodeQueryState(Files.readAllBytes(state), null);
  }

  private static BlockValidator validator() {
    return new BlockValidator(new HashMap<>(), new ProtocolParams(44, 155_381), 0, true);
  }

  /** (−) No RATIFY seed and no trackers: the monitor is not armed, the major still is. */
  @Test
  void theServedMajorIsWiredWhenNoMonitorCanBeArmed(@TempDir Path dir) throws IOException {
    SnapshotNodeQueryState served = served(dir);
    BlockValidator blocks = validator();

    assertNull(GovernanceBoot.buildRatifyMonitor(null, null, null, served, blocks, null));

    assertEquals(
        SERVED_MAJOR,
        blocks.enactedProtocolMajorOrDefault(),
        "a snapshot boot judges blocks under the served major, not the compiled-in "
            + Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
  }

  /** (−) A ledger-state tracker but no seed: the same early return, the same requirement. */
  @Test
  void theServedMajorIsWiredWhenOnlyTheSeedIsMissing(@TempDir Path dir) throws IOException {
    SnapshotNodeQueryState served = served(dir);
    BlockValidator blocks = validator();

    assertNull(
        GovernanceBoot.buildRatifyMonitor(
            null, null, new LedgerStateTracker(), served, blocks, null));

    assertEquals(SERVED_MAJOR, blocks.enactedProtocolMajorOrDefault());
  }

  /** (+) The wired major follows the served pparams when an enactment rewrites them. */
  @Test
  void theWiredMajorFollowsAnEnactment(@TempDir Path dir) throws IOException {
    SnapshotNodeQueryState served = served(dir);
    BlockValidator blocks = validator();
    GovernanceBoot.buildRatifyMonitor(null, null, null, served, blocks, null);

    served.enact(
        Enact.applyHardFork(
            served.protocolParametersCbor(), new Governance.ProtocolVersion(12, 0)));

    assertEquals(12, blocks.enactedProtocolMajorOrDefault());
  }

  /** (+) Without served pparams (a from-genesis boot) there is nothing to wire. */
  @Test
  void withoutServedPParamsTheValidatorKeepsTheDefault() {
    BlockValidator blocks = validator();

    assertNull(GovernanceBoot.buildRatifyMonitor(null, null, null, null, blocks, null));

    assertEquals(Phase2Validator.DEFAULT_PROTOCOL_MAJOR, blocks.enactedProtocolMajorOrDefault());
  }
}
