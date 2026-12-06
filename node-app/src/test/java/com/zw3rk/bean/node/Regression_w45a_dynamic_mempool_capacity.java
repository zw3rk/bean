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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * w45a: the default mempool capacity is upstream's dynamic one ({@code Mempool/Capacity.hs:54-93}):
 * {@code 2 × (block capacity + EB reservation)}, recomputed when the governing parameters change,
 * the EB reservation only while a quorum is reachable (Praos fallback otherwise). An explicit
 * override ({@code --mempool-capacity-bytes}, {@code -Dcardano.bean.mempool.bytes}) stays fixed.
 */
final class Regression_w45a_dynamic_mempool_capacity {

  @AfterEach
  void clearProperty() {
    System.clearProperty(FullNodeMain.MEMPOOL_BYTES_PROP);
  }

  /** A parameter set that differs from the zero one only in {@code maxBlockBodySize}. */
  private static ProtocolParams withBody(long maxBlockBodySize) {
    ProtocolParams b = new ProtocolParams(0, 0);
    return new ProtocolParams(
        b.minFeeA(),
        b.minFeeB(),
        b.keyDeposit(),
        b.poolDeposit(),
        b.maxTxSize(),
        b.coinsPerUtxoByte(),
        b.minFeeRefScriptCostPerByte(),
        b.collateralPercentage(),
        b.maxValSize(),
        b.maxCollateralInputs(),
        b.maxTxExUnitsMem(),
        b.maxTxExUnitsSteps(),
        b.govActionDeposit(),
        b.costModels(),
        b.priceMem(),
        b.priceSteps(),
        maxBlockBodySize,
        b.maxBlockExUnitsMem(),
        b.maxBlockExUnitsSteps(),
        b.drepDeposit(),
        b.eMax(),
        b.maxRefScriptSizePerTx(),
        b.maxRefScriptSizePerBlock(),
        b.maxBlockHeaderSize(),
        b.minPoolCost(),
        b.maxTxExUnitsPresent(),
        b.refScriptCostStride(),
        b.refScriptCostMultiplier(),
        b.maxTxSizePresent(),
        b.maxValSizePresent(),
        b.depositsPresent(),
        b.drepAndProposalDepositsPresent());
  }

  private static Mempool assemble(String... args) {
    NodeConfig cfg = NodeConfig.parse(args);
    long bytes =
        FullNodeMain.mempoolCapacityBytes(
            cfg.mempoolCapacityBytes(), () -> FullNodeMain.stockMempoolCapacityBytes(90_112));
    Mempool m = Mempool.witnessesValid(bytes);
    MempoolBoot.installDynamicCapacity(m, cfg, null, () -> 90_112L);
    return m;
  }

  /** (+) A governance change of maxBlockBodySize moves the stock capacity, no restart. */
  @Test
  void aParameterChangeRecomputesTheStockCapacity() {
    Mempool m = assemble("--network", "mainnet");
    assertTrue(m.dynamicCapacity() instanceof DynamicMempoolCapacity);
    assertEquals(178_176L, m.capacityBytes(), "boot: 2 × (90112 − 1024)");

    m.setProtocolParams(withBody(131_072));
    assertEquals(2L * (131_072 - 1024), m.capacityBytes());
    m.setProtocolParamsAndMajor(withBody(65_536), 10);
    assertEquals(129_024L, m.capacityBytes());
  }

  /** (+/-) Quorum reachable: block + EB; quorum impossible: the Praos sizing, and back again. */
  @Test
  void aQuorumThatCannotBeReachedFallsBackToPraosSizing() {
    AtomicLong eb = new AtomicLong(1_000_000);
    DynamicMempoolCapacity dyn = new DynamicMempoolCapacity(true, () -> 0, 90_112, 1_000_000);
    dyn.attachLeios(() -> 90_112, eb::get);
    Mempool m = Mempool.witnessesValid(1);
    m.setDynamicCapacity(dyn);
    assertEquals(2_178_176L, m.capacityBytes(), "2 × ((90112 − 1024) + 1000000)");

    eb.set(0); // the committee can no longer reach tau
    m.recomputeCapacity();
    assertEquals(178_176L, m.capacityBytes(), "Praos: 2 × (90112 − 1024)");

    eb.set(1_000_000); // an epoch boundary restores it
    m.recomputeCapacity();
    assertEquals(2_178_176L, m.capacityBytes());
  }

  /** (+) Both explicit forms stay fixed through parameter changes; no dynamic rule is installed. */
  @Test
  void anExplicitOverrideWinsAndStaysFixed() {
    Mempool cli = assemble("--network", "mainnet", "--mempool-capacity-bytes", "1000000");
    assertNull(cli.dynamicCapacity());
    cli.setProtocolParams(withBody(131_072));
    // CN48 (owner ruling 2026-12-06): the override is rounded up to whole 89 088 B blocks.
    assertEquals(1_069_056L, cli.capacityBytes());

    System.setProperty(FullNodeMain.MEMPOOL_BYTES_PROP, "134217728");
    Mempool prop = assemble("--network", "mainnet");
    assertNull(prop.dynamicCapacity());
    prop.setProtocolParamsAndMajor(withBody(131_072), 10);
    assertEquals(134255616L, prop.capacityBytes());
    assertTrue(FullNodeMain.mempoolBytesOverridden(0));
  }

  /** (+) On a --leios node a governed maxBlockBodySize change moves the block part. */
  @Test
  void aGovernedBodySizeMovesTheLeiosCapacity() {
    DynamicMempoolCapacity dyn = new DynamicMempoolCapacity(true, () -> 0, 90_112, 1_000_000);
    Mempool m = Mempool.witnessesValid(1);
    m.setDynamicCapacity(dyn);
    assertEquals(2_178_176L, m.capacityBytes(), "before enactment: sizeRb");
    m.setProtocolParams(withBody(131_072));
    assertEquals(2L * ((131_072 - 1024) + 1_000_000), m.capacityBytes());
  }
}
