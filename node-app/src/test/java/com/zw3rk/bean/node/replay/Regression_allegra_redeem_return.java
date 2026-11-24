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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Release item 2 (mainnet from genesis vs Koios, 2026-11-21): the import fold kept the unredeemed
 * AVVM outputs after the Allegra hard fork, so its UTxO exceeded the chain's (db-sync {@code
 * ada_pots.utxo}) by exactly 318,200,635 ADA from the boundary into epoch 236 on. cardano-ledger's
 * Shelley-to-Allegra translation moves every redeem output the Byron UTxO stashed to the reserves
 * ({@code returnRedeemAddrsToReserves}). The fold must take them out before its first Allegra (or
 * later) block, once.
 */
final class Regression_allegra_redeem_return {

  private static final long AVVM_COIN = 318_200_635_000_000L;
  private static final long OTHER_COIN = 5_000_000L;

  private static MultiEraReplay foldWithOneAvvmAndOneOtherOutput() {
    MultiEraReplay fold = new MultiEraReplay(2_000_000L);
    byte[] redeemKey = new byte[32];
    Arrays.fill(redeemKey, (byte) 7);
    fold.seedByronAvvm(redeemKey, AVVM_COIN);
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 9);
    fold.seedOutput(txId, 0, OTHER_COIN);
    return fold;
  }

  private static List<byte[]> previewAlonzoBlocks() throws IOException {
    try (InputStream in =
        Regression_allegra_redeem_return.class.getResourceAsStream(
            "/immutable/preview-alonzo-head.cbor")) {
      List<byte[]> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        blocks.add(b.raw());
      }
      return blocks;
    }
  }

  @Test
  void theFirstPostShelleyBlockReturnsTheRedeemOutputsOnce() throws IOException {
    List<byte[]> alonzo = previewAlonzoBlocks();
    MultiEraReplay fold = foldWithOneAvvmAndOneOtherOutput();
    long[] before = fold.utxoCountAndLovelace();
    assertArrayEquals(new long[] {2, AVVM_COIN + OTHER_COIN}, before);

    fold.applyBlocks(alonzo.subList(0, 1));
    assertEquals(1, fold.redeemReturnedOutputs(), "the AVVM output left the UTxO");
    assertEquals(AVVM_COIN, fold.redeemReturnedLovelace());
    assertTrue(fold.redeemReturnIncomplete(), "a coin-only seed leaves the redeem set unknown");

    // The control: the same block on a fold without the AVVM output leaves the same UTxO.
    MultiEraReplay control = new MultiEraReplay(2_000_000L);
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 9);
    control.seedOutput(txId, 0, OTHER_COIN);
    control.applyBlocks(alonzo.subList(0, 1));
    assertArrayEquals(control.utxoCountAndLovelace(), fold.utxoCountAndLovelace());

    fold.applyBlocks(alonzo.subList(1, alonzo.size()));
    assertEquals(1, fold.redeemReturnedOutputs(), "the translation runs once");
  }

  @Test
  void enterArmRunsTheTranslationAtTheBoundaryNotAgainAtTheBlock() throws IOException {
    MultiEraReplay fold = foldWithOneAvvmAndOneOtherOutput();
    fold.enterArm(2); // Shelley: nothing to do
    assertEquals(0, fold.redeemReturnedOutputs());
    fold.enterArm(MultiEraReplay.ALLEGRA_ARM);
    assertArrayEquals(new long[] {1, OTHER_COIN}, fold.utxoCountAndLovelace());
    fold.applyBlocks(previewAlonzoBlocks().subList(0, 1));
    assertEquals(1, fold.redeemReturnedOutputs());
    assertEquals(AVVM_COIN, fold.redeemReturnedLovelace());
  }
}
