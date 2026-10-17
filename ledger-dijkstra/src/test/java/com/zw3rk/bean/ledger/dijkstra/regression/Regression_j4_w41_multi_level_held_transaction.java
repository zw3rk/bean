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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHashCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.scriptCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * J4 Part 2 regression: a held multi-level W41 transaction updates the mempool's working UTxO,
 * input-watch index, dependent closure, {@code ForgeRetention}, and {@link BlockPacker} across all
 * projected levels (sub-transactions first in key-23 order, then the top-level transaction).
 */
final class Regression_j4_w41_multi_level_held_transaction {

  private static final WitnessSet.PlutusScript SUCCEEDING_V4_SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "5902700102009800aba3aba0aba1ab9cabd8488888c8a64dd6000c8a4006452003229375800d229001914800c8"
                      + "a4cc03d2004001914800c8a40064526602a9003000c8a4cc05d2006001911919499b8748002400a44004991949"
                      + "9b874800a401244004c99b874801a401244004c99b8748022401244004c99b874802a401244004c99b87480124"
                      + "01244004c99b8748032401244004994800c004d9900491000a4465266ebccdd2a4004660466ea4dd7181100c25"
                      + "eb824cdc4000a40013301f001375801732633021490103505436004994a132993300575a02d24a34a0c800d28d"
                      + "282002933004200130220029250a510dd6801198009000cc07e4012440029bab00a400ca51660024003301f900"
                      + "491000a6eac01900333200922001488c08e600240032001919baf30220020019bac00e40106640124400291499"
                      + "80190009810800c9284c08e600240032001919baf00393758003220024dd600920080452003280098019810800"
                      + "a50021111911801000991800800914800c88ca4c0180066600a00a005323302730080020013300500500218038"
                      + "0152f5c0cc005d4cdd7180ec80148800532980091bab00191ba600191949811000e002002c009300175b237500"
                      + "0329337109000000e00580080090014009375601a8008888c8c0040048a4006526008600d200322001488cc098"
                      + "cdd84801c88008600e0046600a00a00323300400400152f5bded8c040042232230020013230010012290019499"
                      + "baf3005004900191001246600800800324a2a501baa01200132633004491035054350049a930c8c004004888e4"
                      + "006445266e1d2000005994c00401e003003401c66e040152002801a464c6600c92010350543700498931"));

  private static final byte[] COLLATERAL_IN = filled(32, 0xD4);

  @AfterEach
  void resetSeam() {
    TxLevelProjection.resetForTesting();
  }

  @Test
  void subTransactionSpentInputIsRemovedFromWorkingUtxo() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W41));

    byte[] subRawBody = subBody(guards(keyHashCredential()));
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] hierarchyTx = signed(parentRawBody);

    Mempool mempool = newMempool(utxoWithCollateral());
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(hierarchyTx));
    assertEquals(1, mempool.size());

    // A second transaction that attempts to spend SUB_IN (already consumed by the held
    // hierarchy's sub-transaction) must be rejected with BadInputsUtxo.
    byte[] doubleSpendSubInBody = body(inputs(SUB_IN), outputs(SUB_COIN - FEE), fee(FEE));
    byte[] doubleSpendSubInTx = signed(doubleSpendSubInBody);

    Mempool.Result second = mempool.admit(doubleSpendSubInTx);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            second,
            () -> "Expected BadInputsUtxo on sub-tx input double-spend, got: " + second);
    assertTrue(
        rejected.structured().filter(ConwayApplyTxErr.BadInputsUtxo.class::isInstance).isPresent(),
        () -> "Expected BadInputsUtxo in structured error: " + rejected);
  }

  @Test
  void subTransactionProducedOutputIsAvailableInWorkingUtxoAndEvictsDependents() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W41));

    byte[] subRawBody =
        body(inputs(SUB_IN), outputsToSigner(SUB_COIN), guards(keyHashCredential()));
    byte[] subTxId = Blake2b.hash256(subRawBody);
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] hierarchyTx = signed(parentRawBody);

    Map<Transaction.Input, UtxoEntry> utxo = utxoWithCollateral();
    Mempool mempool = newMempool(utxo);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(hierarchyTx));

    // A child transaction spending the sub-transaction's produced output (subTxId, 0) must be
    // admitted because the working UTxO overlay includes all sub-transaction outputs.
    byte[] childBody = body(inputs(subTxId), outputs(SUB_COIN - FEE), fee(FEE));
    byte[] childTx = signed(childBody);

    Mempool.Result childResult = mempool.admit(childTx);
    assertInstanceOf(
        Mempool.Accepted.class,
        childResult,
        () -> "Expected child spending sub-tx output to be admitted, got: " + childResult);
    assertEquals(2, mempool.size());

    // When the sub-transaction's input disappears from the base UTxO and the mempool revalidates,
    // both the hierarchy and its child spending the sub-transaction's output must be dropped.
    utxo.remove(new Transaction.Input(SUB_IN, 0));
    mempool.revalidate();
    assertEquals(0, mempool.size());
  }

  @Test
  void confirmedBlockSpendingSubTransactionInputEvictsHeldHierarchy() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W41));

    byte[] subRawBody = subBody(guards(keyHashCredential()));
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] hierarchyTx = signed(parentRawBody);

    Map<Transaction.Input, UtxoEntry> utxo = utxoWithCollateral();
    Mempool mempool = newMempool(utxo);
    mempool.setRevalNoopDetector(true);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(hierarchyTx));
    assertEquals(1, mempool.size());

    // A confirmed on-chain transaction spends SUB_IN; pruneConfirmed must decline the R1 no-op
    // fast path (via watchedInputRefs indexing all sub-transaction inputs) and evict the held
    // hierarchy on incremental revalidation.
    byte[] competingBody = body(inputs(SUB_IN), outputs(SUB_COIN - FEE), fee(FEE));
    byte[] competingRaw = signed(competingBody);
    Transaction competingTx = ConwayTx.decodeTransaction(competingRaw).body();

    utxo.remove(new Transaction.Input(SUB_IN, 0));
    mempool.pruneConfirmed(List.of(competingTx.txId()), competingTx.inputs(), 0L);
    assertEquals(0, mempool.size());
  }

  @Test
  void forgeRetentionTracksSubTransactionOutputsAndBlockPackerHandlesTag6AndPlutusV4() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W41));

    byte[] subRawBody =
        body(inputs(SUB_IN), outputsToSigner(SUB_COIN), guards(keyHashCredential()));
    byte[] subTxId = Blake2b.hash256(subRawBody);
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] hierarchyTx = signed(parentRawBody);

    byte[] childBody = body(inputs(subTxId), outputs(SUB_COIN - FEE), fee(FEE));
    byte[] childTx = signed(childBody);

    Mempool mempool = newMempool(utxoWithCollateral());
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(hierarchyTx));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(childTx));

    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(2, held.size());
    Mempool.Tx heldHierarchy = held.get(0);
    Mempool.Tx heldChild = held.get(1);
    assertEquals(2, heldHierarchy.levels().size());
    assertEquals(2, TxLevelProjection.active().levelsOf(heldHierarchy.rawBody()).size());

    // If BlockPacker skips the hierarchy (e.g. for size) and keeps only the child, ForgeRetention
    // must recognize that subTxId was produced in the mempool (not on chain) and drop the child.
    List<Mempool.Tx> retainedWithoutParent =
        Mempool.retainForgeable(held, List.of(heldChild), null);
    assertEquals(0, retainedWithoutParent.size());

    // When both the hierarchy and the child are in the packed subset in order, ForgeRetention
    // retains both because the hierarchy's sub-transaction produces subTxId.
    List<Mempool.Tx> retainedWithParent =
        Mempool.retainForgeable(held, List.of(heldHierarchy, heldChild), null);
    assertEquals(2, retainedWithParent.size());

    // BlockPacker must also pack a held W41 transaction carrying a PlutusV4 witness (key 8) and a
    // guarding redeemer (tag 6) without failing in ConwayTx.decodeWitnessSet, accounting for its
    // declared ExUnits.
    byte[] v4GuardedRaw = plutusV4GuardedTx(SUCCEEDING_V4_SCRIPT, 14_000_000L, 10_000_000_000L);
    Mempool v4Pool = newMempool(utxoWithCollateral());
    assertInstanceOf(Mempool.Accepted.class, v4Pool.admit(v4GuardedRaw));
    List<Mempool.Tx> v4Held = v4Pool.snapshot();
    BlockPacker.Packed<Mempool.Tx> packed =
        BlockPacker.pack(
            v4Held,
            tx -> tx.toRawTx().orElseThrow(),
            new BlockPacker.Limits(0, 20_000_000L, 20_000_000_000L),
            0);
    assertEquals(1, packed.selected().size());
    assertEquals(14_000_000L, packed.exUnitsMem());
    assertEquals(10_000_000_000L, packed.exUnitsSteps());
  }

  @Test
  void
      multiLevelDirectDepositsPartialWithdrawalsAndIntraHierarchyCertsSurviveRevalidateAndForgeRetention() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W41));

    byte[] freshSeed = filled(32, 0x43);
    byte[] freshVkey = com.zw3rk.bean.crypto.Ed25519.derivePublicKey(freshSeed);
    byte[] freshKh = Blake2b.hash224(freshVkey);
    Credential signerCred = Credential.keyHash(keyHash());
    Credential freshCred = Credential.keyHash(freshKh);
    byte[] signerAcctBytes = rewardAccountBytes(keyHash());
    byte[] freshAcctBytes = rewardAccountBytes(freshKh);

    // Base state: signerCred is registered with 1_000 lovelace in its reward account; freshCred is
    // unregistered.
    com.zw3rk.bean.ledger.conway.RewardAccountView rewardAccounts =
        new com.zw3rk.bean.ledger.conway.RewardAccountView() {
          @Override
          public Accounts lookup(java.util.Collection<Credential> credentials) {
            Map<Credential, Long> balances = new HashMap<>();
            if (credentials.contains(signerCred)) {
              balances.put(signerCred, 1_000L);
            }
            return new Accounts(new java.util.HashSet<>(credentials), balances, 1L);
          }

          @Override
          public long accountsVersion() {
            return 1L;
          }
        };
    com.zw3rk.bean.ledger.conway.CertState baseCertState =
        new com.zw3rk.bean.ledger.conway.CertState(
            Map.of(signerCred, 0L), Map.of(), Map.of(), Map.of(), Map.of());

    // Sub-tx: registers freshCred (cert tag 7, deposit 0), partially withdraws 400 from signerCred
    // (< 1_000 initial balance), and direct-deposits 500 back into signerCred.
    Field regFreshCert =
        new Field(
            4,
            set(
                new CborWriter()
                    .writeArrayHeader(3)
                    .writeUInt(7)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeBytes(freshKh)
                    .writeUInt(0)
                    .toByteArray()));
    Field subWdrl =
        new Field(
            5,
            new CborWriter()
                .writeMapHeader(1)
                .writeBytes(signerAcctBytes)
                .writeUInt(400)
                .toByteArray());
    Field subDirectDeposit =
        new Field(
            25,
            new CborWriter()
                .writeMapHeader(1)
                .writeBytes(signerAcctBytes)
                .writeUInt(500)
                .toByteArray());
    byte[] subRawBody =
        body(
            inputs(SUB_IN),
            outputs(SUB_COIN + 400 - 500),
            regFreshCert,
            subWdrl,
            guards(keyHashCredential()),
            subDirectDeposit);
    byte[] subTx = signedByBoth(subRawBody, freshSeed, freshVkey);

    // Parent tx: withdraws another 600 from signerCred (total hierarchy withdrawal 400 + 600 =
    // 1_000 <= 1_000 initial balance) and direct-deposits 300 into freshCred (registered by subTx).
    Field parentWdrl =
        new Field(
            5,
            new CborWriter()
                .writeMapHeader(1)
                .writeBytes(signerAcctBytes)
                .writeUInt(600)
                .toByteArray());
    Field parentDirectDeposit =
        new Field(
            25,
            new CborWriter()
                .writeMapHeader(1)
                .writeBytes(freshAcctBytes)
                .writeUInt(300)
                .toByteArray());
    byte[] parentRawBody =
        body(
            inputs(HierarchyWire.PARENT_IN),
            outputs(HierarchyWire.PARENT_COIN - FEE + 600 - 300),
            fee(FEE),
            parentWdrl,
            subTransactions(subTx),
            parentDirectDeposit);
    byte[] hierarchyTx = signed(parentRawBody);

    // Follow-up standalone tx: partially withdraws 350 from signerCred (relying on the +500
    // direct_deposit credited by subTx leaving 500 in the overlay) and 200 from freshCred (relying
    // on subTx's registration and parentTx's +300 direct_deposit).
    Field followUpWdrl =
        new Field(
            5,
            new CborWriter()
                .writeMapHeader(2)
                .writeBytes(signerAcctBytes)
                .writeUInt(350)
                .writeBytes(freshAcctBytes)
                .writeUInt(200)
                .toByteArray());
    byte[] followUpRawBody =
        body(inputs(COLLATERAL_IN), outputs(2_000_000L - FEE + 350 + 200), fee(FEE), followUpWdrl);
    byte[] followUpTx = signedByBoth(followUpRawBody, freshSeed, freshVkey);

    Mempool mempool = newMempool(utxoWithCollateral());
    mempool.setRewardAccounts(rewardAccounts);
    mempool.setCertStateSource(
        com.zw3rk.bean.ledger.conway.CertStateSource.fixed(baseCertState));

    Mempool.Result first = mempool.admit(hierarchyTx);
    assertInstanceOf(
        Mempool.Accepted.class, first, () -> "Expected hierarchyTx to be admitted, got: " + first);
    Mempool.Result second = mempool.admit(followUpTx);
    assertInstanceOf(
        Mempool.Accepted.class,
        second,
        () -> "Expected followUpTx to be admitted against overlay state, got: " + second);
    assertEquals(2, mempool.size());

    // Both held transactions must survive full Mempool.revalidate() and
    // ForgeRetention.retainForgeable().
    mempool.revalidate();
    assertEquals(2, mempool.size());

    List<Mempool.Tx> held = mempool.snapshot();
    List<Mempool.Tx> retained =
        Mempool.retainForgeable(held, held, rewardAccounts, mempool.forgeValidationState());
    assertEquals(2, retained.size());
  }

  private static byte[] rewardAccountBytes(byte[] keyHash28) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xe0; // key-hash reward account on testnet (network 0)
    System.arraycopy(keyHash28, 0, acct, 1, 28);
    return acct;
  }

  private static byte[] signedByBoth(byte[] rawBody, byte[] seed2, byte[] vkey2) {
    byte[] txId = Blake2b.hash256(rawBody);
    byte[] rawWitness =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(HierarchyWire.vkey())
            .writeBytes(com.zw3rk.bean.crypto.Ed25519.sign(HierarchyWire.SEED, txId))
            .writeArrayHeader(2)
            .writeBytes(vkey2)
            .writeBytes(com.zw3rk.bean.crypto.Ed25519.sign(seed2, txId))
            .toByteArray();
    return transaction(rawBody, rawWitness, null);
  }

  private static Field outputsToSigner(long coin) {
    byte[] kh = keyHash();
    byte[] addr = new byte[1 + kh.length];
    addr[0] = 0x60; // enterprise key-hash address (testnet)
    System.arraycopy(kh, 0, addr, 1, kh.length);
    return new Field(
        1,
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(coin)
            .toByteArray());
  }

  private static Mempool newMempool(Map<Transaction.Input, UtxoEntry> utxo) {
    Mempool mempool = new Mempool(utxo, pparamsWithV4CostModel(), -1, 1_000_000L);
    mempool.setDijkstraTip(() -> true);
    return mempool;
  }

  private static ProtocolParams pparamsWithV4CostModel() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWithCollateral() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    Credential payment = Credential.keyHash(keyHash());
    utxo.put(
        new Transaction.Input(COLLATERAL_IN, 0),
        new UtxoEntry(2_000_000L, payment, MultiAsset.EMPTY));
    return utxo;
  }

  private static byte[] plutusV4GuardedTx(WitnessSet.PlutusScript script, long mem, long steps) {
    Field guardingRedeemer =
        new Field(
            5,
            new CborWriter()
                .writeMapHeader(1)
                .writeArrayHeader(2)
                .writeUInt(6)
                .writeUInt(0)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeArrayHeader(2)
                .writeUInt(mem)
                .writeUInt(steps)
                .toByteArray());
    byte[] sdh =
        com.zw3rk.bean.ledger.conway.ScriptIntegrity.scriptDataHash(
                guardingRedeemer.value(),
                null,
                com.zw3rk.bean.ledger.conway.ScriptIntegrity.languageViews(
                    Map.of(
                        WitnessSet.PlutusScript.Language.V4,
                        pparamsWithV4CostModel()
                            .costModels()
                            .forLanguage(CostModels.PLUTUS_V4)
                            .orElseThrow())))
            .orElseThrow();
    Field scriptDataHash = new Field(11, new CborWriter().writeBytes(sdh).toByteArray());
    Field collateral = new Field(13, set(input(COLLATERAL_IN)));
    byte[] rawBody =
        parentBody(scriptDataHash, collateral, guards(scriptCredential(script.scriptHash())));
    Field v4Witness =
        new Field(
            8,
            new CborWriter()
                .writeTag(258)
                .writeArrayHeader(1)
                .writeBytes(script.cbor())
                .toByteArray());
    byte[] rawWitness = witnessSet(rawBody, guardingRedeemer, v4Witness);
    return transaction(rawBody, rawWitness, null);
  }
}
