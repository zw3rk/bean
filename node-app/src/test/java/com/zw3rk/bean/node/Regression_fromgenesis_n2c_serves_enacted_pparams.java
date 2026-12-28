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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The from-genesis N2C stale-serve (QuantumDingo epoch 10): on a from-genesis boot with {@code
 * -Dcardano.bean.ratify.enact} ON (the default), {@code GetCurrentPParams} must serve the enacted
 * parameters the ledger enforces — {@code maxTxExUnits}, {@code maxTxSize}, {@code
 * maxBlockBodySize}, the protocol version — in the birth era's array shape (54 Dijkstra / 31
 * Conway), and a rollback across the enacting boundary must restore the prior epoch's answer.
 * With the flag OFF the WS76 F2 deferral (genesis values for keys outside the followed set) is
 * preserved.
 */
final class Regression_fromgenesis_n2c_serves_enacted_pparams {

  private static final HexFormat HEX = HexFormat.of();
  private static final String PROPERTY = Enact.RATIFY_ENACT_PROPERTY;

  /** The property's value before this test instance touched it (JUnit news an instance per test). */
  private final String previousProperty = System.getProperty(PROPERTY);

  @AfterEach
  void clean() {
    if (previousProperty == null) {
      System.clearProperty(PROPERTY);
    } else {
      System.setProperty(PROPERTY, previousProperty);
    }
  }

  /** {@code [0, BlockQuery]} around {@code QueryIfCurrent} era 7 {@code [3] GetCurrentPParams}. */
  private static final byte[] DIJKSTRA_QUERY = HEX.parseHex("8200820082078103");

  /** The same in era 6 (Conway). */
  private static final byte[] CONWAY_QUERY = HEX.parseHex("8200820082068103");

  private static byte[] pair(long mem, long steps) {
    return new CborWriter().writeArrayHeader(2).writeUInt(mem).writeUInt(steps).toByteArray();
  }

  private static byte[] update(Object... keyValues) {
    CborWriter w = new CborWriter().writeMapHeader(keyValues.length / 2);
    for (int i = 0; i < keyValues.length; i += 2) {
      w.writeUInt((Long) keyValues[i]);
      Object v = keyValues[i + 1];
      if (v instanceof byte[] bytes) {
        w.writeEncoded(bytes);
      } else {
        w.writeUInt((Long) v);
      }
    }
    return w.toByteArray();
  }

  /** The {@code protocol_param_update} QuantumDingo enacted entering epoch 10 (plus sizes). */
  private static byte[] epoch10Update() {
    return update(
        2L, 262_144L, // maxBlockBodySize
        3L, 65_536L, // maxTxSize
        20L, pair(16_500_000L, 10_000_000_000L), // maxTxExUnits
        21L, pair(62_000_000L, 40_000_000_000L)); // maxBlockExUnits
  }

  private static ProtocolParams servedParams(LocalStateQueryHandler dispatcher, byte[] query) {
    byte[] reply = dispatcher.answer(query);
    CborReader wrapped = new CborReader(MemorySegment.ofArray(reply));
    assertEquals(1L, wrapped.readArrayHeader(), "QueryIfCurrent succeeded");
    byte[] served = wrapped.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return SnapshotLoader.protocolParamsFromArray(served);
  }

  private static int servedWidth(LocalStateQueryHandler dispatcher, byte[] query) {
    byte[] reply = dispatcher.answer(query);
    CborReader wrapped = new CborReader(MemorySegment.ofArray(reply));
    wrapped.readArrayHeader();
    byte[] served = wrapped.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return GenesisPParams.slots(served).size();
  }

  /**
   * Appends one stored block at {@code slot} and returns its hash. The ChainDb tip is what
   * {@code snapshotForSession()} captures the point/epoch from, so a session test needs real
   * blocks: an empty store pins slot 0 / epoch 0 whatever the follower has enacted.
   */
  private static byte[] appendBlock(ChainDb db, long blockNo, long slot) {
    byte[] body = new byte[32];
    Arrays.fill(body, (byte) (blockNo + 1));
    body[0] = (byte) (slot >>> 8);
    body[1] = (byte) slot;
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
    return hash;
  }

  /** Binds a follower into a chain query state exactly as LedgerStage's from-genesis boot does. */
  private static ChainNodeQueryState boundState(ChainDb db, FromGenesisParamFollower follower) {
    var reader = new ChainDbChainReader(db, false, new PendingHeaderBuffer());
    ChainNodeQueryState state = new ChainNodeQueryState(reader);
    LedgerStage.bindConwayParameters(follower, state, EpochSchedule.fromGenesis(21_600));
    state.bindGenesisPParams(() -> follower.state().servedArrayFor(follower.currentEpoch()));
    return state;
  }

  @Test
  void dijkstraBornServesTheEnactedArrayAndRollbackRestoresThePriorEpoch(@TempDir Path dir)
      throws Exception {
    System.clearProperty(PROPERTY); // ratify.enact ON by default
    GenesisParamState state = B4Rig.b1State();
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    FromGenesisParamFollower follower = FromGenesisParamFollower.armForTesting(state, mempool);
    // The store tip must reach epoch 10 (slot >= 10 * 21_600) for a captured session to pin the
    // epoch-10 point; the epoch-9 block is the rollback target below.
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] epoch9Hash = appendBlock(db, 0, 9 * 21_600L);
    appendBlock(db, 1, 10 * 21_600L);
    ChainNodeQueryState queryState = boundState(db, follower);
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            1_640_000L, queryState, () -> Era.DIJKSTRA, null, null);

    ProtocolParams genesis = servedParams(dispatcher, DIJKSTRA_QUERY);
    assertEquals(GenesisPParams.WIDTH, servedWidth(dispatcher, DIJKSTRA_QUERY), "54-wide Dijkstra");
    assertEquals(12L, Enact.protocolVersionOf(state.servedArrayFor(0)).major());
    assertNotEquals(262_144L, genesis.maxBlockBodySize(), "fixture genesis is the pre-enactment value");
    assertNotEquals(65_536L, genesis.maxTxSize(), "fixture genesis is the pre-enactment value");

    follower.onEnacted(10, List.of(epoch10Update()));

    ProtocolParams enacted = servedParams(dispatcher, DIJKSTRA_QUERY);
    assertEquals(16_500_000L, enacted.maxTxExUnitsMem());
    assertEquals(10_000_000_000L, enacted.maxTxExUnitsSteps());
    assertEquals(65_536L, enacted.maxTxSize());
    assertEquals(262_144L, enacted.maxBlockBodySize());
    assertEquals(62_000_000L, enacted.maxBlockExUnitsMem());
    assertEquals(genesis.costModels(), enacted.costModels(), "cost models ride along unchanged");
    assertEquals(12L, Enact.protocolVersionOf(state.servedArrayFor(follower.currentEpoch())).major());
    assertEquals(0L, state.staleDistinctTotal(), "no WS76 F2 deferral with the flag on");
    assertEquals(enacted, mempool.publishedProtocolParams(), "N2C serves what the mempool enforces");

    // An acquired session pins the enacted array at acquire (HC5), through the epoch-keyed source.
    LocalStateQueryHandler session = dispatcher.snapshotForSession();
    ProtocolParams pinned = servedParams(session, DIJKSTRA_QUERY);
    assertEquals(16_500_000L, pinned.maxTxExUnitsMem());
    assertEquals(65_536L, pinned.maxTxSize());
    assertEquals(262_144L, pinned.maxBlockBodySize());

    // Roll the STORE back first, as a reorg does (the follower's rollback runs after, in the sink
    // phase): in that window the tip is epoch 9 while the follower still sits at epoch 10, and the
    // tip-indexed parameter source must not serve the epoch-10 enactment at the epoch-9 tip.
    assertTrue(db.switchToFork(epoch9Hash, List.of()), "store rolled back to the epoch-9 block");
    ProtocolParams duringRollback = servedParams(dispatcher, DIJKSTRA_QUERY);
    assertEquals(
        genesis.maxTxExUnitsMem(),
        duringRollback.maxTxExUnitsMem(),
        "store at epoch 9, follower not yet rolled back: no future-epoch answer");
    assertEquals(
        genesis.maxTxSize(),
        duringRollback.maxTxSize(),
        "store at epoch 9, follower not yet rolled back: maxTxSize restored");
    assertEquals(
        genesis.maxBlockBodySize(),
        duringRollback.maxBlockBodySize(),
        "store at epoch 9, follower not yet rolled back: maxBlockBodySize restored");

    follower.onRollback(9);
    ProtocolParams rolledBack = servedParams(dispatcher, DIJKSTRA_QUERY);
    assertEquals(genesis.maxTxExUnitsMem(), rolledBack.maxTxExUnitsMem(), "rollback restores epoch 9");
    assertEquals(genesis.maxTxSize(), rolledBack.maxTxSize());
    assertEquals(genesis.maxBlockBodySize(), rolledBack.maxBlockBodySize());
    ProtocolParams pinnedAfterRollback = servedParams(session, DIJKSTRA_QUERY);
    assertEquals(
        16_500_000L,
        pinnedAfterRollback.maxTxExUnitsMem(),
        "the acquired session stays pinned at its point");
    assertEquals(
        65_536L,
        pinnedAfterRollback.maxTxSize(),
        "the acquired session stays pinned at epoch 10 maxTxSize");
    assertEquals(
        262_144L,
        pinnedAfterRollback.maxBlockBodySize(),
        "the acquired session stays pinned at epoch 10 maxBlockBodySize");
  }

  @Test
  void ratifyEnactOffPreservesTheWs76F2DeferralOnN2c(@TempDir Path dir) throws Exception {
    System.setProperty(PROPERTY, "false");
    GenesisParamState state = B4Rig.b1State();
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    FromGenesisParamFollower follower = FromGenesisParamFollower.armForTesting(state, mempool);
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    appendBlock(db, 0, 9 * 21_600L);
    appendBlock(db, 1, 10 * 21_600L); // tip at epoch 10, where the enactment is in force
    ChainNodeQueryState queryState = boundState(db, follower);
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            1_640_000L, queryState, () -> Era.DIJKSTRA, null, null);

    ProtocolParams genesis = servedParams(dispatcher, DIJKSTRA_QUERY);
    follower.onEnacted(10, List.of(epoch10Update()));

    ProtocolParams served = servedParams(dispatcher, DIJKSTRA_QUERY);
    assertEquals(genesis.maxTxExUnitsMem(), served.maxTxExUnitsMem(), "key 20 deferred with the flag off");
    assertEquals(genesis.maxTxSize(), served.maxTxSize(), "key 3 deferred with the flag off");
    assertEquals(
        16_500_000L, mempool.publishedProtocolParams().maxTxExUnitsMem(), "the mempool still follows");
    assertEquals(4L, state.staleDistinctTotal(), "keys 2, 3, 20, 21 are recorded stale");
  }

  @Test
  void conwayBornServesThe31WideEnactedArray(@TempDir Path dir) throws Exception {
    System.clearProperty(PROPERTY);
    // An epoch-zero Conway profile (shelley major 10), as N2cWiringTest stages it.
    for (String name :
        Set.of("shelley-genesis.json", "alonzo-genesis.json", "conway-genesis.json")) {
      try (var fixture = getClass().getResourceAsStream("/genesis/live-d68984be/" + name)) {
        String json = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
        json =
            json.replace("\"major\": 12", "\"major\": 10")
                .replace("\"exUnitsMem\": 16500000", "\"exUnitsMem\": 14000000");
        Files.writeString(dir.resolve(name), json);
      }
    }
    Path shelleyFile = dir.resolve("shelley-genesis.json");
    ShelleyGenesis shelley = ShelleyGenesis.parse(Files.readString(shelleyFile));
    FromGenesisParamFollower.Built built = FromGenesisParamFollower.buildConway(shelleyFile, shelley);
    assertNotNull(built.state(), built.why());
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(FullNodeMain.armFromGenesisMempool(mempool, new HashMap<>(), shelley, 0));
    FromGenesisParamFollower follower = FromGenesisParamFollower.arm(built, mempool, true);
    assertNotNull(follower);
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("db/immutable")), 2160);
    byte[] epoch0Hash = appendBlock(db, 0, 10);
    appendBlock(db, 1, 21_600L); // tip at epoch 1, where the enactment below is in force
    ChainNodeQueryState queryState = boundState(db, follower);
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            shelley.networkMagic(), queryState, () -> Era.CONWAY, null, null);

    assertEquals(
        GenesisPParams.CONWAY_WIDTH, servedWidth(dispatcher, CONWAY_QUERY), "31-wide Conway");
    follower.onEnacted(1, List.of(epoch10Update()));
    ProtocolParams enacted = servedParams(dispatcher, CONWAY_QUERY);
    assertEquals(16_500_000L, enacted.maxTxExUnitsMem());
    assertEquals(65_536L, enacted.maxTxSize());
    assertEquals(10L, Enact.protocolVersionOf(built.state().servedArrayFor(1)).major());
    assertTrue(db.switchToFork(epoch0Hash, List.of()), "store rolled back to the epoch-0 block");
    follower.onRollback(0);
    assertEquals(
        14_000_000L, servedParams(dispatcher, CONWAY_QUERY).maxTxExUnitsMem(), "rollback restores");
  }
}
