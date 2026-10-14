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

/**
 * LF1 step 2: a snapshot-less (from-genesis) boot arms the full-validation mempool on its own
 * condition, not on the Leios wire. The wire used to decide it alone ({@code StorageStage}), so a
 * devnet without Leios — whose wire is {@code NONE} once the flag is off — would have kept a
 * witness-only mempool and admitted transactions no ledger rule had checked.
 *
 * <p><b>The upstream rule.</b> The stock node checks every new mempool transaction against the
 * ledger, with no era or network condition: {@code validateNewTransaction} runs {@code applyTx} on
 * it (ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0}, the version cardano-node
 * 11.0.1 builds against, {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:363-364}).
 * There is no ledger-tree rule for a node's mempool mode; the ledger rules it applies are the
 * {@code LEDGER} transition both trees define.
 */
final class Regression_lf1_from_genesis_mempool_without_leios {

  /** (−) A node without --leios, on the flag-off wire, must still arm it. */
  @Test
  void aDevnetWithoutLeiosArmsTheFromGenesisMempool() {
    NodeConfig noLeios =
        NodeConfig.parse(new String[] {"--network", "leios", "--leios-wire", "none"});
    assertFalse(noLeios.leios());
    assertTrue(
        StorageStage.armsFromGenesisMempool(noLeios),
        "a from-genesis devnet without --leios keeps full mempool validation");
  }

  /** (+) Neighbours: a node without --leios on its default wire, and a Leios node on a wire. */
  @Test
  void theLeiosNodeKeepsTodaysRule() {
    assertTrue(StorageStage.armsFromGenesisMempool(NodeConfig.parse(new String[] {})));
    assertTrue(
        StorageStage.armsFromGenesisMempool(
            NodeConfig.parse(
                new String[] {"--network", "leios", "--leios", "--leios-wire", "demo"})));
    // A Leios node that switched its wire off keeps the relaxed mempool it had before the flag.
    assertFalse(
        StorageStage.armsFromGenesisMempool(
            NodeConfig.parse(
                new String[] {"--network", "leios", "--leios", "--leios-wire", "none"})));
  }
}
