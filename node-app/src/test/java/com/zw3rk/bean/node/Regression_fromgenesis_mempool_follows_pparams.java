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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWNER 2026-11-02: the from-genesis mempool runs on the network's protocol parameters and follows
 * every enacted {@code ParameterChange} ({@link FromGenesisParamFollower}), on the live magic-164
 * genesis files. Each case admits under the values in force, enacts an update the way the RATIFY
 * monitor delivers it (the {@code protocol_param_update} map for the entering epoch), and checks
 * that admission judges by the NEW values and that the rebuild drops held transactions they make
 * invalid. Then: nothing enacted changes nothing; a rollback restores; a re-fold of a stored chain
 * with a past enactment boots on the current value.
 */
final class Regression_fromgenesis_mempool_follows_pparams {

  @TempDir Path dir;

  @AfterEach
  void clean() {
    System.clearProperty(FromGenesisParamFollower.PROPERTY);
  }

  private record Rig(
      Map<Transaction.Input, UtxoEntry> utxo,
      Mempool mempool,
      GenesisParamState state,
      FromGenesisParamFollower follower) {
    ProtocolParams pp() {
      return mempool.publishedProtocolParams();
    }
  }

  /** The from-genesis mempool as the boot arms it, then handed to the follower. */
  private static Rig rig(Map<Transaction.Input, UtxoEntry> utxo) throws Exception {
    Mempool mempool = B4Rig.armed(utxo, 1 << 22);
    GenesisParamState state = B4Rig.b1State();
    return new Rig(utxo, mempool, state, FromGenesisParamFollower.armForTesting(state, mempool));
  }

  private static byte[] update(int key, byte[] value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeEncoded(value).toByteArray();
  }

  private static byte[] pair(long a, long b) {
    return new CborWriter().writeArrayHeader(2).writeUInt(a).writeUInt(b).toByteArray();
  }

  private static long minFee(ProtocolParams p, byte[] tx) {
    return p.minFeeExact(B4Rig.minFeeSize(tx), 0, BigInteger.ZERO, BigInteger.ZERO)
        .longValueExact();
  }

  /**
   * A payment from {@code in} (coin {@code coin}) paying exactly the minimum fee plus {@code
   * extra}.
   */
  private static byte[] payAtMinFee(ProtocolParams p, Transaction.Input in, long coin, long extra) {
    long fee = minFee(p, B4Rig.pay(in, 300_000, coin - 300_000)) + extra;
    return B4Rig.pay(in, fee, coin - fee);
  }

  private static boolean holds(Mempool m, byte[] tx) {
    byte[] id = Mempool.Tx.decode(tx, 12).transaction().txId();
    return m.txIds().stream().anyMatch(h -> java.util.Arrays.equals(h, id));
  }

  // ------------------------------------------------------------------ the default source

  @Test
  void theArmedMempoolRunsOnTheNetworkParametersNotTheShelleyScalars() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input f = B4Rig.fund(u, 0, 5_000_000);
    Rig r = rig(u);
    ProtocolParams network = SnapshotLoader.protocolParamsFromArray(r.state().enactedArrayFor(0));
    assertEquals(network, r.pp(), "the mempool runs on B1's enacted view at genesis");
    assertEquals(network, r.follower().current());
    assertEquals(4310L, r.pp().coinsPerUtxoByte(), "the live alonzo/babbage value, not 0");
    assertEquals(16_500_000L, r.pp().maxTxExUnitsMem());
    assertEquals(1L, r.follower().changes(), "the boot hand-over is the one change");
    assertEquals(64, r.follower().currentHash().length());
    // (-) The shelley scalars admitted an output below min-ADA; the network refuses it.
    Mempool.Rejected refused =
        assertInstanceOf(
            Mempool.Rejected.class,
            r.mempool().admit(B4Rig.pay(f, 200_000, 500_000, 4_300_000), true));
    assertTrue(refused.reason().contains("min-UTxO"), refused.reason());
  }

  @Test
  void theExplicitOverrideKeepsTheFrozenScalars() throws Exception {
    System.setProperty(FromGenesisParamFollower.PROPERTY, FromGenesisParamFollower.GENESIS_SCALARS);
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    ProtocolParams armed = mempool.publishedProtocolParams();
    // The B4 rig state is the 54-entry Dijkstra state: the birth travels with it.
    FromGenesisParamFollower.Built built =
        new FromGenesisParamFollower.Built(B4Rig.b1State(), null, Optional.of(Era.DIJKSTRA));
    assertNull(FromGenesisParamFollower.arm(built, mempool, true), "the override arms nothing");
    assertSame(
        armed, mempool.publishedProtocolParams(), "the mempool keeps what it was armed with");
    System.clearProperty(FromGenesisParamFollower.PROPERTY);
    assertNull(
        FromGenesisParamFollower.arm(FromGenesisParamFollower.Built.notBuilt("x"), mempool, true),
        "no state: nothing to follow");
    assertNull(
        FromGenesisParamFollower.arm(built, mempool, false), "a mempool not armed from genesis");
  }

  // ------------------------------------------------------------------ maxTxSize (key 3)

  @Test
  void aLoweredMaxTxSizeDropsTheHeldTxAndRejectsANewOneARaisedOneAdmitsAgain() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input a = B4Rig.fund(u, 0, 5_000_000);
    Transaction.Input b = B4Rig.fund(u, 1, 5_000_000);
    Rig r = rig(u);
    byte[] held = payAtMinFee(r.pp(), a, 5_000_000, 1_000);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(held, true));
    long size = B4Rig.minFeeSize(held);

    r.follower().onEnacted(2, List.of(update(3, B4Rig.uint(size - 20))));
    assertEquals(size - 20, r.pp().maxTxSize(), "the enacted maxTxSize is in force");
    assertEquals(0, r.mempool().size(), "the rebuild dropped the now-oversized held tx");
    Mempool.Rejected refused =
        assertInstanceOf(
            Mempool.Rejected.class,
            r.mempool().admit(payAtMinFee(r.pp(), b, 5_000_000, 1_000), true));
    assertTrue(refused.reason().contains("exceeds maxTxSize"), refused.reason());

    r.follower().onEnacted(3, List.of(update(3, B4Rig.uint(32_768))));
    assertEquals(32_768, r.pp().maxTxSize());
    assertInstanceOf(
        Mempool.Accepted.class, r.mempool().admit(payAtMinFee(r.pp(), b, 5_000_000, 1_000), true));
  }

  // ------------------------------------------------------------------ min fee (keys 0, 1)

  @Test
  void aRaisedMinFeeDropsTheHeldTxAndJudgesNewTxsByTheNewFee() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input a = B4Rig.fund(u, 0, 5_000_000);
    Transaction.Input b = B4Rig.fund(u, 1, 5_000_000);
    Rig r = rig(u);
    ProtocolParams before = r.pp();
    byte[] held = payAtMinFee(before, a, 5_000_000, 10);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(held, true));

    r.follower().onEnacted(4, List.of(update(0, B4Rig.uint(100)), update(1, B4Rig.uint(200_000))));
    assertEquals(100, r.pp().minFeeA());
    assertEquals(200_000, r.pp().minFeeB());
    assertTrue(!holds(r.mempool(), held), "the held tx no longer covers the fee");
    // (-) the old minimum is short now; (+) the new minimum is enough.
    Mempool.Rejected refused =
        assertInstanceOf(
            Mempool.Rejected.class, r.mempool().admit(payAtMinFee(before, b, 5_000_000, 10), true));
    assertTrue(refused.reason().contains("min-fee"), refused.reason());
    assertInstanceOf(
        Mempool.Accepted.class, r.mempool().admit(payAtMinFee(r.pp(), b, 5_000_000, 10), true));
  }

  @Test
  void aLoweredMinFeeAdmitsWhatTheGenesisFeeRefused() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input a = B4Rig.fund(u, 0, 5_000_000);
    Rig r = rig(u);
    byte[] cheap = B4Rig.pay(a, 100_000, 4_900_000); // below 155381 + 44 * size
    assertInstanceOf(Mempool.Rejected.class, r.mempool().admit(cheap, true));
    r.follower().onEnacted(2, List.of(update(1, B4Rig.uint(50_000))));
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(cheap, true));
  }

  // ------------------------------------------------------------------ maxTxExUnits (key 20)

  @Test
  void aLoweredMaxTxExUnitsRejectsAPlutusTxTheGenesisCapAdmitted() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 10_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 6_000_000);
    Rig r = rig(u);
    ProtocolParams p = r.pp();
    byte[] tx =
        B4Rig.plutusSpend(
            spent, 10_000_000, coll, 3_000_000, 2_000_000, 1_000_000_000L, p.costModels(), 12);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(tx, true), "under 16.5M/10G");
    r.follower().onEnacted(2, List.of(update(20, pair(1_000_000, 10_000_000_000L))));
    assertEquals(1_000_000, r.pp().maxTxExUnitsMem());
    assertEquals(0, r.mempool().size(), "the rebuild dropped it: 2M mem is over the new cap");
    Mempool.Rejected refused =
        assertInstanceOf(Mempool.Rejected.class, r.mempool().admit(tx, true));
    assertTrue(refused.reason().contains("maxTxExUnits"), refused.reason());
  }

  // ------------------------------------------------------------------ cost models (key 18)

  @Test
  void anEnactedCostModelChangesTheScriptDataHashTheMempoolRequires() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input spent = B4Rig.fundScript(u, 0, 10_000_000);
    Transaction.Input coll = B4Rig.fund(u, 1, 6_000_000);
    Rig r = rig(u);
    CostModels old = r.pp().costModels();
    long[] v3 = old.byLanguage().get(CostModels.PLUTUS_V3).clone();
    v3[0] = v3[0] + 1;
    byte[] models = new CostModels(Map.of(CostModels.PLUTUS_V3, v3)).encodeCbor();
    byte[] underOld =
        B4Rig.plutusSpend(spent, 10_000_000, coll, 3_000_000, 1_000_000, 1_000_000, old, 12);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(underOld, true));

    r.follower().onEnacted(2, List.of(update(18, models)));
    assertTrue(
        java.util.Arrays.equals(v3, r.pp().costModels().byLanguage().get(CostModels.PLUTUS_V3)),
        "the enacted V3 model is in force");
    assertEquals(
        old.byLanguage().get(CostModels.PLUTUS_V1).length,
        r.pp().costModels().byLanguage().get(CostModels.PLUTUS_V1).length,
        "an update of one language keeps the others");
    assertEquals(0, r.mempool().size(), "its script_data_hash binds the old models: dropped");
    Mempool.Rejected refused =
        assertInstanceOf(Mempool.Rejected.class, r.mempool().admit(underOld, true));
    assertTrue(refused.reason().contains("script_data_hash"), refused.reason());
    byte[] underNew =
        B4Rig.plutusSpend(
            spent, 10_000_000, coll, 3_000_000, 1_000_000, 1_000_000, r.pp().costModels(), 12);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(underNew, true));
  }

  // ------------------------------------------------------------------ the forge's packing limits

  /**
   * The from-genesis forge packs against the parameters its mempool runs on: the genesis scalars'
   * zero block execution budget (no Plutus tx in an RB) became the network's, and an enacted
   * maxBlockBodySize / maxBlockExUnits (keys 2, 21) reaches the packer at once.
   */
  @Test
  void theForgePacksAgainstTheEnactedBlockLimits() throws Exception {
    Rig r = rig(new HashMap<>());
    var source =
        ProducerWiring.fromGenesisForgeParams(java.util.Optional.of(B4Rig.shelley()), r.mempool());
    var warned = new java.util.concurrent.atomic.AtomicBoolean();
    var genesis = ProducerWiring.blockPackingLimits(null, source.get(), warned);
    assertEquals(r.pp().maxBlockBodySize(), genesis.maxBlockBodySize());
    assertEquals(r.pp().maxBlockExUnitsMem(), genesis.maxBlockExUnitsMem());
    assertTrue(genesis.maxBlockExUnitsMem() > 0, "the network's budget, not the scalars' 0");

    r.follower()
        .onEnacted(
            2,
            List.of(update(2, B4Rig.uint(131_072)), update(21, pair(80_000_000, 40_000_000_000L))));
    var enacted = ProducerWiring.blockPackingLimits(null, source.get(), warned);
    assertEquals(131_072, enacted.maxBlockBodySize());
    assertEquals(80_000_000, enacted.maxBlockExUnitsMem());
    assertEquals(40_000_000_000L, enacted.maxBlockExUnitsSteps());
    assertEquals(131_072, ProducerWiring.liveMaxBlockBodySize(null, source.get()));
    // (-) Before the mempool is armed the scalars stand; without a genesis there is nothing.
    var unarmed =
        ProducerWiring.fromGenesisForgeParams(
            java.util.Optional.of(B4Rig.shelley()), Mempool.witnessesValid(1 << 20));
    assertEquals(B4Rig.g(), unarmed.get());
    assertNull(
        ProducerWiring.fromGenesisForgeParams(java.util.Optional.empty(), r.mempool()).get());
  }

  // ------------------------------------------------------------------ no change, rollback

  @Test
  void aBoundaryThatEnactsNothingLeavesTheMempoolUntouched() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input a = B4Rig.fund(u, 0, 5_000_000);
    Rig r = rig(u);
    byte[] held = payAtMinFee(r.pp(), a, 5_000_000, 1_000);
    assertInstanceOf(Mempool.Accepted.class, r.mempool().admit(held, true));
    ProtocolParams before = r.pp();
    long version = r.mempool().changeVersion();
    for (long epoch = 1; epoch <= 5; epoch++) {
      r.follower().onEnacted(epoch, List.of());
    }
    // A key the mempool does not read (a Leios key) is not a mempool change either.
    r.follower().onEnacted(6, List.of(update(45, B4Rig.uint(300_000))));
    assertSame(before, r.pp(), "setProtocolParams was never called");
    assertEquals(1L, r.follower().changes());
    assertEquals(version, r.mempool().changeVersion(), "no rebuild");
    assertTrue(holds(r.mempool(), held));
    assertEquals(6, r.follower().currentEpoch());
  }

  @Test
  void aRollbackAcrossTheEnactingBoundaryRestoresThePreviousValues() throws Exception {
    Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
    Transaction.Input a = B4Rig.fund(u, 0, 5_000_000);
    Rig r = rig(u);
    ProtocolParams genesis = r.pp();
    r.follower().onEnacted(3, List.of(update(3, B4Rig.uint(100))));
    assertEquals(100, r.pp().maxTxSize());
    assertInstanceOf(
        Mempool.Rejected.class, r.mempool().admit(payAtMinFee(genesis, a, 5_000_000, 1_000), true));
    r.follower().onRollback(2);
    assertEquals(genesis, r.pp(), "the boundary into epoch 3 is undone");
    assertInstanceOf(
        Mempool.Accepted.class, r.mempool().admit(payAtMinFee(genesis, a, 5_000_000, 1_000), true));
    // The re-crossing enacts again.
    r.follower().onEnacted(3, List.of(update(3, B4Rig.uint(100))));
    assertEquals(100, r.pp().maxTxSize());
    assertEquals(0, r.mempool().size());
  }

  // ------------------------------------------------------------------ the boot re-fold

  /**
   * A boot over a stored chain whose P1 ({@code govActionDeposit} 100 000 ada to 200 000 ada)
   * enacted entering epoch 3, wired as LedgerStage wires it: the mempool comes out of the re-fold
   * on the CURRENT value, and a rollback into epoch 2 puts the genesis value back.
   */
  @Test
  void aRefoldOfAStoredChainWithAPastEnactmentBootsOnTheCurrentValue() throws Exception {
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    GenesisParamState state = B4Rig.b1State();
    FromGenesisParamFollower follower = FromGenesisParamFollower.armForTesting(state, mempool);
    assertEquals(100_000_000_000L, mempool.publishedProtocolParams().govActionDeposit());
    try (ChainDb full = Ws56GenesisChainFixtures.chain(dir.resolve("full"))) {
      Ws56GenesisChainFixtures.Node node =
          Ws56GenesisChainFixtures.boot(
              full,
              CollateralFeeStore.inMemory(),
              null,
              dir.resolve("scratch"),
              new LedgerPoint(0L, new byte[32]),
              ValidationStage.enactedUpdatesSink(null, null, mempool, null, follower),
              LedgerStage.versionTap(follower, null));
      assertEquals(
          200_000_000_000L,
          mempool.publishedProtocolParams().govActionDeposit(),
          "P1 enacted entering epoch 3: the re-folded mempool runs on it");
      assertTrue(follower.currentEpoch() >= 3, "the follower is at the tip's epoch");
      assertEquals(2L, follower.changes(), "the boot hand-over, then P1");
      ProtocolParams atTip = mempool.publishedProtocolParams();

      node.monitor().setRolledBackToEpochSink(LedgerStage.withFollowerRollback(null, follower));
      node.monitor()
          .rollbackTo(new LedgerPoint(2 * Ws56GenesisChainFixtures.EPOCH + 6, new byte[32]));
      assertEquals(
          100_000_000_000L,
          mempool.publishedProtocolParams().govActionDeposit(),
          "the boundary into epoch 3 is undone");
      assertNotEquals(atTip, mempool.publishedProtocolParams());
    }
  }
}
