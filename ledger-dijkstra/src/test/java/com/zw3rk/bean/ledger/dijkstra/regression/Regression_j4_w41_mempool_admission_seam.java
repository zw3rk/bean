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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHashCredential;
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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * J4 Part 1 regression: W41 mempool admission seam judges Dijkstra hierarchy (key 23), guard (tag
 * 6), and PlutusV4 script (key 8) transactions with phase 1 ({@code DijkstraLedgerValidator}) and
 * phase 2 ({@code DijkstraPhase2}) against the mempool's working UTxO under {@link
 * LeiosPrototype#W41}, while leaving Conway, W35, and W36 mempool admission unchanged.
 */
final class Regression_j4_w41_mempool_admission_seam {

  /**
   * Upstream {@code purposeIsWellformedNoDatum SPlutusV4} ({@code Examples.hs:766-800} at {@code
   * 505fa722}): checks {@code txInfoGuards !! ix == ScriptCredential sh} and {@code isJust
   * txInfoSubTxIx == isNothing topTxInfo}, returning unit when the V4 guarding context is
   * well-formed.
   */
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

  /** Upstream {@code alwaysFailsNoDatum SPlutusV4} ({@code Examples.hs:243-261}). */
  private static final WitnessSet.PlutusScript FAILING_V4_SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a45"
                      + "32601200328009805000a50024928d280375400499319801a49035054350049a931"));

  private static final byte[] COLLATERAL_IN = filled(32, 0xD4);
  private static final byte[] REF_V4_IN = filled(32, 0xE5);
  private static final byte[] OTHER_KEY_HASH = filled(28, 0x55);

  @AfterEach
  void resetSeam() {
    TxLevelProjection.resetForTesting();
  }

  @Test
  void w41MempoolAdmitsValidHierarchyAndRejectsPhase1Failure() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));

    byte[] subRawBody = subBody(guards(keyHashCredential()));
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] validHierarchyTx = signed(parentRawBody);

    Mempool mempool = newMempool();
    Mempool.Result added = mempool.admit(validHierarchyTx);
    assertInstanceOf(Mempool.Accepted.class, added, () -> "Expected Accepted but got: " + added);
    assertEquals(1, mempool.size());

    // A hierarchy whose sub-transaction requires a guard key hash that has not signed the
    // sub-transaction must be rejected by DijkstraLedgerValidator in phase 1.
    byte[] otherKeyCred =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(OTHER_KEY_HASH).toByteArray();
    byte[] badSubRawBody = subBody(guards(otherKeyCred));
    byte[] badSubTx = signed(badSubRawBody);
    byte[] badParentRawBody = parentBody(subTransactions(badSubTx));
    byte[] invalidHierarchyTx = signed(badParentRawBody);

    Mempool secondMempool = newMempool();
    Mempool.Result rejected = secondMempool.admit(invalidHierarchyTx);
    Mempool.Rejected phase1Rejected = assertInstanceOf(Mempool.Rejected.class, rejected);
    assertTrue(
        phase1Rejected.reason().contains("missing required vkey witness"), phase1Rejected.reason());
    assertEquals(0, secondMempool.size());
  }

  @Test
  void w41MempoolJudgesGuardTag6AndPlutusV4Key8InPhase2() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));

    byte[] succeedingTx =
        plutusV4GuardedTx(
            SUCCEEDING_V4_SCRIPT, /* tag6Redeemer= */ true, 14_000_000L, 10_000_000_000L);
    Mempool mempool = newMempool();
    Mempool.Result added = mempool.admit(succeedingTx);
    assertInstanceOf(Mempool.Accepted.class, added, () -> "Expected Accepted but got: " + added);

    // Same shape and valid phase-1 witnesses, but the V4 script fails in phase 2.
    byte[] failingScriptTx =
        plutusV4GuardedTx(
            FAILING_V4_SCRIPT, /* tag6Redeemer= */ true, 14_000_000L, 10_000_000_000L);
    Mempool failingMempool = newMempool();
    Mempool.Result rejectedFailing = failingMempool.admit(failingScriptTx);
    Mempool.Rejected failingRejected = assertInstanceOf(Mempool.Rejected.class, rejectedFailing);
    assertTrue(
        failingRejected.reason().contains("phase-2")
            || failingRejected.reason().contains("ValidationTagMismatch"),
        failingRejected.reason());

    // Succeeding script, but zero execution units in its tag-6 redeemer -> rejected by phase 2.
    byte[] zeroBudgetTx = plutusV4GuardedTx(SUCCEEDING_V4_SCRIPT, /* tag6Redeemer= */ true, 0L, 0L);
    Mempool zeroBudgetMempool = newMempool();
    Mempool.Result rejectedBudget = zeroBudgetMempool.admit(zeroBudgetTx);
    Mempool.Rejected budgetRejected = assertInstanceOf(Mempool.Rejected.class, rejectedBudget);
    assertTrue(
        budgetRejected.reason().contains("phase-2")
            || budgetRejected.reason().contains("ValidationTagMismatch"),
        budgetRejected.reason());

    // Missing the required tag-6 guarding redeemer -> rejected.
    byte[] missingRedeemerTx =
        plutusV4GuardedTx(
            SUCCEEDING_V4_SCRIPT, /* tag6Redeemer= */ false, 14_000_000L, 10_000_000_000L);
    Mempool missingRedeemerMempool = newMempool();
    Mempool.Result rejectedMissing = missingRedeemerMempool.admit(missingRedeemerTx);
    Mempool.Rejected missingRejected = assertInstanceOf(Mempool.Rejected.class, rejectedMissing);
    assertTrue(
        missingRejected.reason().contains("MissingRedeemers")
            || missingRejected.reason().contains("redeemer"),
        missingRejected.reason());
  }

  @Test
  void conwayW35AndW36MempoolAdmissionRemainsUnchanged() {
    byte[] subRawBody = subBody(guards(keyHashCredential()));
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] w41HierarchyTx = signed(parentRawBody);
    byte[] w41GuardV4Tx =
        plutusV4GuardedTx(
            SUCCEEDING_V4_SCRIPT, /* tag6Redeemer= */ true, 14_000_000L, 10_000_000_000L);

    byte[] plainBody = parentBody();
    byte[] plainConwayTx = signed(plainBody);

    // Default Conway posture: plain Conway tx is admitted; W41 hierarchy and V4/guard tx are
    // rejected.
    TxLevelProjection.resetForTesting();
    assertInstanceOf(Mempool.Accepted.class, newMempool().admit(plainConwayTx));
    assertInstanceOf(Mempool.Rejected.class, newMempool().admit(w41HierarchyTx));
    assertInstanceOf(Mempool.Rejected.class, newMempool().admit(w41GuardV4Tx));

    // W35 posture: plain Conway tx is admitted; W41 hierarchy and V4/guard tx are rejected.
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.NONE));
    assertInstanceOf(Mempool.Accepted.class, newMempool().admit(plainConwayTx));
    assertInstanceOf(Mempool.Rejected.class, newMempool().admit(w41HierarchyTx));
    assertInstanceOf(Mempool.Rejected.class, newMempool().admit(w41GuardV4Tx));

    // W36 posture: plain Conway tx is admitted; W41 hierarchy and V4/guard tx are rejected.
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W36));
    assertInstanceOf(Mempool.Accepted.class, newMempool().admit(plainConwayTx));
    assertInstanceOf(Mempool.Rejected.class, newMempool().admit(w41HierarchyTx));
    assertInstanceOf(Mempool.Rejected.class, newMempool().admit(w41GuardV4Tx));

    // W41 posture: both plain Conway tx and W41 hierarchy tx are admitted on a Dijkstra tip.
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
    Mempool w41PlainPool = newMempool();
    Mempool.Result w41Plain = w41PlainPool.admit(plainConwayTx);
    assertInstanceOf(Mempool.Accepted.class, w41Plain);
    assertTrue(
        Arrays.equals(
            w41PlainPool.snapshot().get(0).transaction().txId(), Blake2b.hash256(plainBody)));
    assertInstanceOf(Mempool.Accepted.class, newMempool().admit(w41HierarchyTx));
  }

  @Test
  void conwayTipMempoolDoesNotAdmitW41ShapesWhenW41SeamIsArmed() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));

    byte[] subRawBody = subBody(guards(keyHashCredential()));
    byte[] subTx = signed(subRawBody);
    byte[] parentRawBody = parentBody(subTransactions(subTx));
    byte[] w41HierarchyTx = signed(parentRawBody);
    byte[] w41GuardV4Tx =
        plutusV4GuardedTx(
            SUCCEEDING_V4_SCRIPT, /* tag6Redeemer= */ true, 14_000_000L, 10_000_000_000L);
    byte[] plainBody = parentBody();
    byte[] plainConwayTx = signed(plainBody);

    // Conway tip (dijkstraTip = false, protocolMajor = 10): even with W41 armed in-process, the
    // mempool must remain in Conway posture and reject W41-only transactions while admitting
    // Conway transactions.
    Mempool conwayTipMempool =
        new Mempool(utxoWithCollateral(), pparamsWithV4CostModel(), -1, 1_000_000L);
    conwayTipMempool.setProtocolMajor(10);
    assertTrue(conwayTipMempool.admissionGeneration().isEmpty());
    assertInstanceOf(Mempool.Rejected.class, conwayTipMempool.admit(w41HierarchyTx));
    assertInstanceOf(Mempool.Rejected.class, conwayTipMempool.admit(w41GuardV4Tx));
    assertInstanceOf(Mempool.Accepted.class, conwayTipMempool.admit(plainConwayTx));
  }

  @Test
  void w41MempoolEnforcesScriptIntegrityPoolRetirementTreasuryAndPerLevelRegistrations() {
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));

    // 1. SEAM-SDH: wrong or missing script_data_hash on a W41 guarded PlutusV4 tx is rejected with
    //    ScriptIntegrityHashMismatch when protocol parameters are fully wired.
    Field collateral = new Field(13, set(input(COLLATERAL_IN)));
    Field badSdh = new Field(11, new CborWriter().writeBytes(filled(32, 0xEE)).toByteArray());
    byte[] badSdhBody =
        parentBody(badSdh, collateral, guards(scriptCredential(SUCCEEDING_V4_SCRIPT.scriptHash())));
    Field v4Witness =
        new Field(
            8,
            new CborWriter()
                .writeTag(258)
                .writeArrayHeader(1)
                .writeBytes(SUCCEEDING_V4_SCRIPT.cbor())
                .toByteArray());
    byte[] badSdhTx =
        transaction(
            badSdhBody,
            witnessSet(badSdhBody, guardingRedeemer(14_000_000L, 10_000_000_000L), v4Witness),
            null);
    byte[] missingSdhTx =
        plutusV4GuardedTxWithoutSdh(
            SUCCEEDING_V4_SCRIPT, /* tag6Redeemer= */ true, 14_000_000L, 10_000_000_000L);
    for (byte[] tx : new byte[][] {badSdhTx, missingSdhTx}) {
      Mempool.Result sdhResult = newEnforcingMempool().admit(tx);
      Mempool.Rejected sdhRejected = assertInstanceOf(Mempool.Rejected.class, sdhResult);
      assertInstanceOf(
          ConwayApplyTxErr.ScriptIntegrityHashMismatch.class,
          sdhRejected.structured().orElse(null),
          sdhRejected.reason());
    }

    // 2. W4-S305-1: when a needed V4 guard script is provided ONLY by a reference input's
    //    scriptRef (no key 8 in witness set), V4 is included in script_data_hash.
    byte[] redeemerOnlyWitnessProbe =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeEncoded(guardingRedeemer(14_000_000L, 10_000_000_000L).value())
            .toByteArray();
    byte[] expectedV4RefSdh =
        ScriptIntegrity.scriptDataHash(
                redeemerOnlyWitnessProbe,
                Set.of(WitnessSet.PlutusScript.Language.V4),
                pparamsForEnforcingMempool().costModels(),
                12)
            .orElseThrow();
    byte[] v4RefBody =
        parentBody(
            new Field(11, new CborWriter().writeBytes(expectedV4RefSdh).toByteArray()),
            collateral,
            guards(scriptCredential(SUCCEEDING_V4_SCRIPT.scriptHash())),
            new Field(18, set(input(REF_V4_IN))));
    byte[] v4RefTx =
        transaction(
            v4RefBody, witnessSet(v4RefBody, guardingRedeemer(14_000_000L, 10_000_000_000L)), null);
    assertInstanceOf(Mempool.Accepted.class, newEnforcingMempool().admit(v4RefTx));

    // 3. SEAM-PRET: pool retirement certificate retiring past cepoch + eMax in a hierarchy is
    //    rejected with StakePoolRetirementWrongEpoch when epochOfSlot is wired on the mempool.
    byte[] retireEpoch50 =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(4)
            .writeBytes(keyHash())
            .writeUInt(50)
            .toByteArray();
    byte[] subRetire = signed(subBody(new Field(4, set(retireEpoch50))));
    byte[] hierarchyRetire = signed(parentBody(subTransactions(subRetire)));
    Mempool pretPool = newEnforcingMempool();
    pretPool.setEpochOfSlot(slot -> 10L);
    pretPool.setCurrentSlot(100L);
    Mempool.Rejected pretRejected =
        assertInstanceOf(Mempool.Rejected.class, pretPool.admit(hierarchyRetire));
    assertInstanceOf(
        ConwayApplyTxErr.StakePoolRetirementWrongEpoch.class,
        pretRejected.structured().orElse(null),
        pretRejected.reason());

    // 4. SEAM-ADMIT-GAPS: treasury value mismatch in a hierarchy is rejected when treasury is
    //    wired.
    byte[] subTreasury =
        signed(subBody(new Field(21, new CborWriter().writeUInt(999L).toByteArray())));
    byte[] hierarchyTreasury = signed(parentBody(subTransactions(subTreasury)));
    Mempool treasuryPool = newEnforcingMempool();
    treasuryPool.setTreasury(epoch -> OptionalLong.of(1_000L));
    Mempool.Result treasuryResult = treasuryPool.admit(hierarchyTreasury);
    Mempool.Rejected treasuryRejected = assertInstanceOf(Mempool.Rejected.class, treasuryResult);
    assertInstanceOf(
        ConwayApplyTxErr.TreasuryValueMismatch.class,
        treasuryRejected.structured().orElse(null),
        treasuryRejected.reason());

    // 5. W4-S305-3: per-level registration threading in SubLedger order. A sub-transaction
    //    registers a stake credential (tag 7, deposit 0) and the parent deregisters it (tag 8,
    //    refund 0): admitted when the sub-transaction registers it first, rejected with
    //    StakeKeyNotRegistered when the parent deregisters an unregistered credential alone.
    byte[] regStake0 = HierarchyCertificateFixtures.regStake(0L);
    byte[] unregStake0 = HierarchyCertificateFixtures.unregStake(0L);
    byte[] subRegisters = signed(subBody(new Field(4, set(regStake0))));
    byte[] parentDeregistersAfterSub =
        signed(parentBody(new Field(4, set(unregStake0)), subTransactions(subRegisters)));
    byte[] parentDeregistersAlone =
        signed(parentBody(new Field(4, set(unregStake0)), subTransactions(signed(subBody()))));

    RewardAccountView emptyAccounts =
        new RewardAccountView() {
          @Override
          public Accounts lookup(Collection<Credential> credentials) {
            return new Accounts(new LinkedHashSet<>(credentials), Map.of(), 1L);
          }

          @Override
          public long accountsVersion() {
            return 1L;
          }
        };

    Mempool regPool1 = newEnforcingMempool();
    regPool1.setRewardAccounts(emptyAccounts);
    regPool1.setCertStateSource(CertStateSource.fixed(CertState.EMPTY));
    assertInstanceOf(
        Mempool.Accepted.class,
        regPool1.admit(parentDeregistersAfterSub),
        "Parent deregistration must see stake registration from sub-transaction in SubLedger"
            + " order");

    Mempool regPool2 = newEnforcingMempool();
    regPool2.setRewardAccounts(emptyAccounts);
    regPool2.setCertStateSource(CertStateSource.fixed(CertState.EMPTY));
    Mempool.Rejected regRejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            regPool2.admit(parentDeregistersAlone),
            "Parent deregistration of unregistered stake credential must be rejected");
    assertInstanceOf(
        ConwayApplyTxErr.StakeKeyNotRegistered.class,
        regRejected.structured().orElse(null),
        regRejected.reason());
  }

  private static Mempool newEnforcingMempool() {
    Map<Transaction.Input, UtxoEntry> utxo = utxoWithCollateral();
    utxo.put(
        new Transaction.Input(REF_V4_IN, 0),
        new UtxoEntry(
            2_000_000L, Credential.keyHash(keyHash()), MultiAsset.EMPTY, SUCCEEDING_V4_SCRIPT));
    Mempool mempool = new Mempool(utxo, pparamsForEnforcingMempool(), -1, 1_000_000L);
    mempool.setDijkstraTip(() -> true);
    return mempool;
  }

  private static ProtocolParams pparamsForEnforcingMempool() {
    return new ProtocolParams(
        0,
        0,
        0,
        0,
        16_384,
        0,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        0,
        pparamsWithV4CostModel().costModels(),
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        18);
  }

  private static Mempool newMempool() {
    Mempool mempool = new Mempool(utxoWithCollateral(), pparamsWithV4CostModel(), -1, 1_000_000L);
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

  private static byte[] plutusV4GuardedTx(
      WitnessSet.PlutusScript script, boolean tag6Redeemer, long mem, long steps) {
    Field collateral = new Field(13, set(input(COLLATERAL_IN)));
    Field redeemer = guardingRedeemer(mem, steps);
    byte[] sdh =
        ScriptIntegrity.scriptDataHash(
                tag6Redeemer ? redeemer.value() : new CborWriter().writeMapHeader(0).toByteArray(),
                null,
                ScriptIntegrity.languageViews(
                    Map.of(
                        WitnessSet.PlutusScript.Language.V4,
                        pparamsWithV4CostModel()
                            .costModels()
                            .forLanguage(CostModels.PLUTUS_V4)
                            .orElseThrow())))
            .orElseThrow();
    Field scriptDataHash = new Field(11, new CborWriter().writeBytes(sdh).toByteArray());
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
    byte[] rawWitness =
        tag6Redeemer ? witnessSet(rawBody, redeemer, v4Witness) : witnessSet(rawBody, v4Witness);
    return transaction(rawBody, rawWitness, null);
  }

  private static byte[] plutusV4GuardedTxWithoutSdh(
      WitnessSet.PlutusScript script, boolean tag6Redeemer, long mem, long steps) {
    Field collateral = new Field(13, set(input(COLLATERAL_IN)));
    byte[] rawBody = parentBody(guards(scriptCredential(script.scriptHash())), collateral);
    Field v4Witness =
        new Field(
            8,
            new CborWriter()
                .writeTag(258)
                .writeArrayHeader(1)
                .writeBytes(script.cbor())
                .toByteArray());
    byte[] rawWitness =
        tag6Redeemer
            ? witnessSet(rawBody, guardingRedeemer(mem, steps), v4Witness)
            : witnessSet(rawBody, v4Witness);
    return transaction(rawBody, rawWitness, null);
  }

  private static Field guardingRedeemer(long mem, long steps) {
    return new Field(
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
  }
}
