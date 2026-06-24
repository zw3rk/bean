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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.SlotTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression: the phase-2 {@code is_valid} differential bench ({@link ReplayBenchmarkMain}) MUST
 * wire the network {@link SlotTime} into its validating {@code BlockValidator}, so the phase-2
 * {@code txInfoValidRange} is built in POSIX time — exactly as the production follow path ({@code
 * FullNodeMain}) does.
 *
 * <p>It previously did not (only {@code FullNodeMain} called {@code setSlotTime}). Over the HE-C5
 * A6 window the bench therefore measured a NON-production configuration: with {@code
 * slotTime=null}, validity intervals were emitted as RAW SLOTS, so DEX validators' deadline checks
 * compared a raw slot (~1.15e8) against a POSIX datum (~1.78e12), took the wrong branch, and
 * spuriously diverged on 1394/4246 blocks (the "memory-over-by-99" budget-exhausted class + the
 * error-term class). Wiring POSIX drove the divergences to 0 — phase-2 is byte-exact on the window.
 *
 * <p>This locks the bench's SlotTime resolution: real networks resolve to the same conversion the
 * production path uses; a synthetic/unrecognized-network corpus keeps the legacy raw-slot path
 * without crashing. The slot→POSIX conversion contract itself is locked by {@code
 * Regression_phase2_validrange_slottime_wiring} (ledger-conway).
 */
final class Regression_bench_replay_slottime {

  @Test
  void realNetworksResolveToProductionSlotTime() {
    for (String net : new String[] {"preview", "preprod", "mainnet"}) {
      Optional<SlotTime> st = ReplayBenchmarkMain.slotTimeForNetwork(net);
      assertTrue(st.isPresent(), net + " must resolve a SlotTime so validRange is POSIX, not slots");
      // The bench must use the IDENTICAL conversion the production follow path applies.
      assertEquals(
          SlotTime.forNetwork(net).posixMillis(1_000_000L),
          st.get().posixMillis(1_000_000L),
          net + " bench SlotTime must match FullNodeMain's SlotTime.forNetwork(" + net + ")");
    }
  }

  @Test
  void syntheticNetworkKeepsLegacyRawSlotPath() {
    assertTrue(
        ReplayBenchmarkMain.slotTimeForNetwork("synthetic-fixture").isEmpty(),
        "an unrecognized (synthetic) network must not crash the bench; it keeps the legacy raw-slot"
            + " path (synthetic corpora carry no real time-locked validators)");
  }
}
