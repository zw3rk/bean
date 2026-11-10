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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B5: a from-genesis boot (the magic-164 producer) had no phase-1 block validator at all, so the
 * branch gate and the anchored ledger judged nothing on it. {@link
 * SnapshotBoot#buildFromGenesisValidator} builds a MONITOR validator beside the from-genesis
 * mempool, and {@link FromGenesisParamFollower} hands it the network's parameters per entering
 * epoch, undoing them on a rollback. Upstream validates every block on every path.
 */
final class Regression_b5_fromgenesis_block_validator {

  private static byte[] update(int key, byte[] value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeEncoded(value).toByteArray();
  }

  /** (+) Built, and never enforcing: it counts, whatever the enforce posture. */
  @Test
  void theFromGenesisValidatorIsBuiltAndMonitorOnly() throws Exception {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    BlockValidator bv =
        SnapshotBoot.buildFromGenesisValidator(
            utxo, null, B4Rig.shelley().protocolParams(), 0, B4Rig.shelley());
    assertNotNull(bv);
    assertFalse(bv.enforcing(), "B5 is MONITOR only: it changes no verdict");
  }

  /** (+) The follower hands over the boot parameters at once, then every enacted change. */
  @Test
  void theFollowerHandsTheValidatorEveryEnactedChange() throws Exception {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    Mempool mempool = B4Rig.armed(utxo, 1 << 20);
    GenesisParamState state = B4Rig.b1State();
    BlockValidator bv =
        SnapshotBoot.buildFromGenesisValidator(
            utxo, null, B4Rig.shelley().protocolParams(), 0, B4Rig.shelley());
    FromGenesisParamFollower follower = FromGenesisParamFollower.armForTesting(state, mempool);
    follower.attachBlockValidator(bv);

    ProtocolParams network = SnapshotLoader.protocolParamsFromArray(state.enactedArrayFor(0));
    assertEquals(network, bv.protocolParamsForEpoch(0).orElseThrow(), "the boot hand-over");
    assertEquals(
        4310L,
        bv.protocolParamsForEpoch(0).orElseThrow().coinsPerUtxoByte(),
        "the network value, not the shelley scalars' 0");

    long before = network.maxTxSize();
    follower.onEnacted(
        2, List.of(update(3, new CborWriter().writeUInt(before - 100).toByteArray())));
    assertEquals(before - 100, bv.protocolParamsForEpoch(2).orElseThrow().maxTxSize());
    assertEquals(before, bv.protocolParamsForEpoch(1).orElseThrow().maxTxSize(), "not before");

    // A rollback across the boundary undoes it for the validator too.
    follower.onRollback(1);
    assertEquals(
        before,
        bv.protocolParamsForEpoch(2).orElseThrow().maxTxSize(),
        "the enactment of epoch 2 is undone");
    assertNotEquals(before - 100, bv.protocolParamsForEpoch(3).orElseThrow().maxTxSize());
  }

  /** (-) Without the hand-over the validator stays on the genesis scalars: why B5 attaches. */
  @Test
  void withoutTheFollowerTheValidatorKeepsTheGenesisScalars() throws Exception {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    BlockValidator bv =
        SnapshotBoot.buildFromGenesisValidator(
            utxo, null, B4Rig.shelley().protocolParams(), 0, B4Rig.shelley());
    assertEquals(
        0L,
        bv.protocolParamsForEpoch(5).orElseThrow().coinsPerUtxoByte(),
        "the shelley-genesis scalars carry no coinsPerUTxOByte");
  }

  /** (+) Review of B5: the MONITOR validator judges at the enacted major (12), not the default. */
  @Test
  void theValidatorJudgesAtTheEnactedMajor() throws Exception {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    Mempool mempool = B4Rig.armed(utxo, 1 << 20);
    GenesisParamState state = B4Rig.b1State();
    BlockValidator bv =
        SnapshotBoot.buildFromGenesisValidator(
            utxo, null, B4Rig.shelley().protocolParams(), 0, B4Rig.shelley());
    assertEquals(11, bv.rulesForSlot(0).major(), "unattached: the compiled-in default");
    FromGenesisParamFollower.armForTesting(state, mempool).attachBlockValidator(bv);
    long enacted = com.zw3rk.bean.ledger.conway.Enact
        .protocolVersionOf(state.enactedArrayFor(0)).major();
    assertEquals(12L, enacted, "the magic-164 genesis files enact major 12");
    assertEquals(12, bv.rulesForSlot(0).major());
  }

  /** (-) Review of B5: a from-genesis boot hands the forge no rules; any other boot does. */
  @Test
  void theFromGenesisValidatorNeverFeedsTheForge() throws Exception {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    BlockValidator bv =
        SnapshotBoot.buildFromGenesisValidator(
            utxo, null, B4Rig.shelley().protocolParams(), 0, B4Rig.shelley());
    assertEquals(null, ProductionStage.forgeRulesSource(bv, B4Rig.g()));
    assertNotNull(ProductionStage.forgeRulesSource(bv, null), "a snapshot boot keeps F5");
    assertEquals(null, ProductionStage.forgeRulesSource(null, null));
  }
}
