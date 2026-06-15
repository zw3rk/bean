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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Leadership-schedule cross-check (env-specific, skipped when the Preview pool keys are absent):
 * the Praos plan's §4.4 gate. A stock cardano-node's {@code query leadership-schedule} for the BEAN
 * pool in Preview epoch 1329 returned exactly one slot — 114840243. bean's own leadership decision
 * ({@link BlockForge#evaluateVrf} + {@link BlockForge#isLeader}), given the same epoch nonce η, the
 * same relative stake σ (set snapshot), and f = 1/20, must agree: led at 114840243, not led at a
 * neighbouring slot. Agreement proves bean would forge exactly the slots it is entitled to on the
 * real network — the producer's core decision, verified without waiting for a live slot.
 */
final class LeadershipCrosscheckDiagnostic {

  // Oracle inputs for Preview epoch 1329 (captured live):
  private static final String ETA_1329 =
      "111d58f6109e5adaaeb567c07cde8d8cf6ddf414501dc777e333446821fa5975"; // protocol-state
  // epochNonce
  private static final long POOL_SET_STAKE = 1_009_004_603_080L; // stake-snapshot pool stakeSet
  private static final long TOTAL_SET_STAKE =
      2_974_613_056_055_363L; // stake-snapshot total stakeSet
  private static final long ORACLE_LED_SLOT = 114_840_243L; // the single slot the oracle scheduled

  @Test
  void beanLeadsExactlyTheOracleScheduledSlot() throws Exception {
    // Point at the BEAN pool's Preview key dir to run; skipped (no hardcoded path) otherwise.
    // -Dcardano.bean.preview.pool-keys=<dir> now reaches the forked test JVM (the convention
    // plugin forwards the cardano.bean.* namespace); BEAN_PREVIEW_POOL_KEYS env var also works.
    String dir = System.getProperty("cardano.bean.preview.pool-keys");
    if (dir == null) {
      dir = System.getenv("BEAN_PREVIEW_POOL_KEYS");
    }
    Assumptions.assumeTrue(
        dir != null && Files.exists(Path.of(dir, "vrf.skey")),
        "set -Dcardano.bean.preview.pool-keys=<dir> to run the Preview leadership cross-check");

    PoolKeys keys = PoolKeys.loadFrom(Path.of(dir));
    byte[] eta = HexFormat.of().parseHex(ETA_1329);
    Ratio sigma = Ratio.of(POOL_SET_STAKE, TOTAL_SET_STAKE);
    Ratio f = Ratio.of(1, 20);

    BlockForge.VrfCert ledCert = BlockForge.evaluateVrf(ORACLE_LED_SLOT, eta, keys.vrfSecretKey());
    assertTrue(
        BlockForge.isLeader(ledCert, sigma, f),
        "bean must lead slot 114840243 — the slot the Preview oracle scheduled (leadership match)");

    // At σ ≈ 0.034% an arbitrary neighbouring slot is led with probability ≈ f·σ ≈ 1.7e-5, so it is
    // (almost surely) not led — bean must agree the oracle did not schedule it.
    BlockForge.VrfCert otherCert =
        BlockForge.evaluateVrf(ORACLE_LED_SLOT + 1, eta, keys.vrfSecretKey());
    assertFalse(
        BlockForge.isLeader(otherCert, sigma, f), "an unscheduled neighbouring slot is not led");
  }
}
