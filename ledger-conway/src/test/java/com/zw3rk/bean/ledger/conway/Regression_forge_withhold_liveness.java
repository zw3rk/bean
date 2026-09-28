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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The forge withhold armed by a protocol-parameter change must not outlive the rebuild, and a
 * rebuild that throws must not publish a stale view or forget that the rebuild is still owed.
 */
final class Regression_forge_withhold_liveness {

  @Test
  @DisplayName("(-) setProtocolParams does not leave the forge withheld")
  void setProtocolParamsDoesNotLeaveTheForgeWithheld() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1L << 20);
    mempool.setProtocolParams(new ProtocolParams(44, 155_381));
    assertFalse(
        mempool.forgeRebuildPending(),
        "setProtocolParams armed the forge withhold and did not rebuild; a producer forges empty"
            + " until the next block");
    assertEquals(0L, mempool.forgeViewEpoch() & 1L, "a committed rebuild leaves an even epoch");
  }

  @Test
  @DisplayName("(-) a throwing rebuild stays withheld until the next rebuild commits")
  void aThrowingRebuildStaysWithheldUntilTheNextRebuild() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1L << 20);
    mempool.failNextRebuild(new IllegalStateException("injected rebuild failure"));
    assertThrows(
        IllegalStateException.class,
        () -> mempool.setProtocolParams(new ProtocolParams(44, 155_381)));
    assertTrue(
        mempool.forgeRebuildPending(),
        "a failed rebuild must keep the forge withheld (no tx validated under the old parameters)");
    assertEquals(0, mempool.forgeSnapshot().size());
    assertTrue(mempool.rebuildFailureCount() >= 1, "the failure is counted");
    // No new arm and no prune: the owed rebuild itself must retry and then release.
    mempool.revalidate();
    assertFalse(mempool.forgeRebuildPending(), "the next successful rebuild releases the forge");
    assertEquals(0L, mempool.forgeViewEpoch() & 1L);
  }
}
