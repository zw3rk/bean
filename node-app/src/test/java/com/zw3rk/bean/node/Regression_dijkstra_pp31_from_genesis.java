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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * <b>DIJKSTRA-PP31-FROMGENESIS</b> — a from-genesis magic-164 node's mempool pparams carry
 * Dijkstra's governed {@code maxRefScriptSizePerBlock} (update key 34, served index 31) and {@code
 * maxRefScriptSizePerTx} (key 35, index 32), from {@code dijkstra-genesis.json} and from enacted
 * governance updates, as upstream's {@code upgradeDijkstraPParams} and {@code ppApplyUpdate} do
 * (cardano-ledger {@code a8202cd7f3}, {@code Dijkstra/PParams.hs:294-295, 337-379}). The forge's
 * per-block reference-script budget reads these pparams ({@code
 * ProducerWiring.retainWithinRefScriptBudget} through {@code Mempool.forgeValidationState()}), and
 * admission bounds each transaction by them.
 *
 * <p>Before: the mempool ran on {@code ShelleyGenesis.protocolParams()} alone, which carries
 * neither field, so both caps fell back to Conway's constants whatever the network declared or
 * enacted.
 *
 * <p>The genesis fixture is the live magic-164 {@code dijkstra-genesis.json} (w35, verbatim). The
 * four ref-script keys it holds are the same four every later generation's file starts with.
 */
final class Regression_dijkstra_pp31_from_genesis {

  private static final int DIJKSTRA_MAJOR = 12;

  private static String resource(String name) throws Exception {
    return Files.readString(Path.of("src/test/resources/genesis/" + name));
  }

  private static ShelleyGenesis shelley() throws Exception {
    return ShelleyGenesis.parse(resource("leios-164-shelley-genesis.json"));
  }

  private static Mempool armedFromGenesis(RefScriptCapSchedule caps) throws Exception {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    assertTrue(FullNodeMain.armFromGenesisMempool(mempool, new HashMap<>(), shelley(), 0, caps));
    return mempool;
  }

  private static ProtocolParams forgePParams(Mempool mempool) {
    Mempool.ForgeValidationState state = mempool.forgeValidationState();
    assertNotNull(state, "an armed mempool publishes its forge validation state");
    return state.pparams();
  }

  /** A {@code protocol_param_update} map of (key, uint value) pairs. */
  private static byte[] update(long... keyValues) {
    CborWriter w = new CborWriter().writeMapHeader(keyValues.length / 2);
    for (int i = 0; i < keyValues.length; i += 2) {
      w.writeUInt(keyValues[i]).writeUInt(keyValues[i + 1]);
    }
    return w.toByteArray();
  }

  /** (−) The live magic-164 genesis values reach the from-genesis mempool as GOVERNED values. */
  @Test
  void theLiveMagic164GenesisCapsReachTheFromGenesisMempool() throws Exception {
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(resource("leios-164-dijkstra-genesis-w35.json"));
    assertEquals(1_048_576, genesis.maxRefScriptSizePerBlock());
    assertEquals(204_800, genesis.maxRefScriptSizePerTx());

    ProtocolParams pp = forgePParams(armedFromGenesis(RefScriptCapSchedule.of(genesis)));

    assertEquals(1_048_576, pp.maxRefScriptSizePerBlock(), "served index 31 is carried");
    assertEquals(204_800, pp.maxRefScriptSizePerTx(), "served index 32 is carried");
    assertEquals(1_048_576, LedgerValidator.refScriptSizeCapPerBlock(DIJKSTRA_MAJOR, pp));
  }

  /** (−) A genesis value that differs from Conway's constant is the one the forge budgets. */
  @Test
  void aNonDefaultGenesisCapIsTheForgeBudget() throws Exception {
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(
            "{\"maxRefScriptSizePerBlock\": 409600, \"maxRefScriptSizePerTx\": 102400,"
                + " \"refScriptCostMultiplier\": 1.2, \"refScriptCostStride\": 25600}");

    ProtocolParams pp = forgePParams(armedFromGenesis(RefScriptCapSchedule.of(genesis)));

    assertEquals(409_600, LedgerValidator.refScriptSizeCapPerBlock(DIJKSTRA_MAJOR, pp));
    assertEquals(102_400, pp.refScriptSizeCapPerTx());
  }

  /** (−) An enacted change to keys 34/35 reaches the mempool from the epoch it enters. */
  @Test
  void anEnactedChangeReachesTheMempool() throws Exception {
    RefScriptCapSchedule caps =
        RefScriptCapSchedule.of(
            DijkstraGenesis.parse(resource("leios-164-dijkstra-genesis-w35.json")));
    Mempool mempool = armedFromGenesis(caps);
    BiConsumer<Long, List<byte[]>> sink =
        ValidationStage.enactedUpdatesSink(null, caps, mempool, shelley().protocolParams());
    assertNotNull(sink, "a from-genesis mempool consumes the enacted updates");

    sink.accept(5L, List.of(update(34, 2_097_152, 35, 409_600)));

    ProtocolParams pp = forgePParams(mempool);
    assertEquals(2_097_152, LedgerValidator.refScriptSizeCapPerBlock(DIJKSTRA_MAJOR, pp));
    assertEquals(409_600, pp.refScriptSizeCapPerTx());
    assertEquals(2_097_152, caps.applyTo(shelley().protocolParams(), 7).maxRefScriptSizePerBlock());
    assertEquals(
        1_048_576,
        caps.applyTo(shelley().protocolParams(), 4).maxRefScriptSizePerBlock(),
        "not in force before the epoch it was enacted into");
  }

  /** (+) A re-crossing that enacts nothing restores the earlier caps; other keys change nothing. */
  @Test
  void aReCrossingRestoresAndUnrelatedKeysAreIgnored() throws Exception {
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    Mempool mempool = armedFromGenesis(caps);
    BiConsumer<Long, List<byte[]>> sink =
        ValidationStage.enactedUpdatesSink(null, caps, mempool, shelley().protocolParams());

    sink.accept(5L, List.of(update(34, 2_097_152)));
    sink.accept(5L, List.of());
    assertEquals(1_048_576, forgePParams(mempool).maxRefScriptSizePerBlock());

    sink.accept(6L, List.of(update(0, 45, 48, 8_000_000))); // minFeeA, the EB cap: not ours
    assertEquals(1_048_576, forgePParams(mempool).maxRefScriptSizePerBlock());
    assertEquals(204_800, forgePParams(mempool).maxRefScriptSizePerTx());
  }

  /** (−) A rollback across a cap-changing boundary restores the mempool's caps immediately. */
  @Test
  void aRollbackRestoresTheMempoolCapsAndAllowsReEnactment() throws Exception {
    RefScriptCapSchedule caps = new RefScriptCapSchedule(1_048_576, 204_800);
    Mempool mempool = armedFromGenesis(caps);
    BiConsumer<Long, List<byte[]>> sink =
        ValidationStage.enactedUpdatesSink(null, caps, mempool, shelley().protocolParams());

    sink.accept(5L, List.of(update(34, 2_097_152, 35, 409_600)));
    assertEquals(2_097_152, forgePParams(mempool).maxRefScriptSizePerBlock());
    assertEquals(409_600, forgePParams(mempool).refScriptSizeCapPerTx());

    ValidationStage.rolledBackSink(null, caps).accept(4L);
    assertEquals(
        1_048_576,
        forgePParams(mempool).maxRefScriptSizePerBlock(),
        "rollback to epoch 4 restores epoch 4's per-block cap in the mempool");
    assertEquals(
        204_800,
        forgePParams(mempool).refScriptSizeCapPerTx(),
        "rollback to epoch 4 restores epoch 4's per-tx cap in the mempool");

    // Re-crossing epoch 5 with the same update re-publishes epoch 5's caps to the mempool.
    sink.accept(5L, List.of(update(34, 2_097_152, 35, 409_600)));
    assertEquals(2_097_152, forgePParams(mempool).maxRefScriptSizePerBlock());
    assertEquals(409_600, forgePParams(mempool).refScriptSizeCapPerTx());
  }

  /** (+) The Leios schedule (EB caps, key 48) is still fed beside the reference-script caps. */
  @Test
  void theLeiosScheduleIsStillFed() throws Exception {
    DijkstraGenesis w36 = DijkstraGenesis.parse(resource("synthetic-dijkstra-genesis-w36.json"));
    LeiosParamsSchedule leios = new LeiosParamsSchedule(w36.leios().orElseThrow(), 1000, 90_112);
    RefScriptCapSchedule caps = RefScriptCapSchedule.of(w36);
    Mempool mempool = armedFromGenesis(caps);

    ValidationStage.enactedUpdatesSink(leios, caps, mempool, shelley().protocolParams())
        .accept(3L, List.of(update(34, 3_000_000, 48, 5_000_000)));

    assertEquals(5_000_000, leios.maxRefScriptSizePerEbFor(3));
    assertEquals(3_000_000, forgePParams(mempool).maxRefScriptSizePerBlock());
  }

  /** (+) A snapshot boot (no from-genesis base) keeps the Leios-only sink, as before. */
  @Test
  void aSnapshotBootKeepsTheLeiosOnlySink() throws Exception {
    DijkstraGenesis w36 = DijkstraGenesis.parse(resource("synthetic-dijkstra-genesis-w36.json"));
    LeiosParamsSchedule leios = new LeiosParamsSchedule(w36.leios().orElseThrow(), 1000, 90_112);
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);

    ValidationStage.enactedUpdatesSink(leios, RefScriptCapSchedule.of(w36), mempool, null)
        .accept(3L, List.of(update(34, 3_000_000, 48, 5_000_000)));

    assertEquals(5_000_000, leios.maxRefScriptSizePerEbFor(3));
    assertEquals(
        ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET,
        mempool.forgeValidationState().pparams().maxRefScriptSizePerBlock(),
        "a snapshot boot's mempool pparams are not touched by this sink");
  }
}
