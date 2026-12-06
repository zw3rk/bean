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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Z-BLOCKEXU, Z-CTXERRP2, X20-REFCAP &amp; W36GUARD-2:
 *
 * <ol>
 *   <li>{@code Cardano.Ledger.Alonzo.Rules.Bbody.validateExUnits} ({@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:158-176, 221}, re-used in Conway
 *       and Dijkstra {@code Bbody.hs:370}) enforces {@code pointWiseExUnits (<=) totalExUnits
 *       maxBlockExUnits} across all top-level transactions in a block ({@code txSeqBlockBodyL}),
 *       failing with {@code TooManyExUnits}. Sub-transaction redeemers are not summed into the
 *       block cap (IF-BLOCKEXU-1). On the follow path, {@link MonitoredRule#BLOCK_EX_UNITS} is
 *       count-only by default when {@code ratify.enact} is off, and enforces when {@code
 *       -Dcardano.bean.blockExUnits.blockEnforce=true} or {@code ratifyEnact} is enabled
 *       (IF-BLOCKEXU-2, W4-S302-3).
 *   <li>{@code phase2DivergencesOver} reports {@code CollectErrors} whenever {@code
 *       Phase2Validator.Result.planValid()} is false (both {@code BadTranslation} and {@code
 *       NoCostModel}), regardless of {@code scriptPlanEnforce} or {@code is_valid} (IF-CTX-2), and
 *       passes Dijkstra {@code guards} to {@code ScriptPurposePlan.enforce} only when {@code
 *       this.enforce && this.scriptPlanEnforce} (IF-BLOCKEXU-4).
 *   <li>Endorser Block closures are not ranking block bodies and are exempt from {@code
 *       checkBlockRefScriptSize} and {@code checkBlockExUnits} (X20-REFCAP).
 *   <li>W36 folded-only guarded transactions do not contribute to {@code poolIds} or {@code
 *       vrfQueries} in {@code openLeg} / {@code boundaryViews}, so a pool registration in an
 *       unjudged W36 guarded transaction cannot mark an unticked boundary leg {@code unjudgeable}
 *       (W36GUARD-2).
 * </ol>
 */
final class Regression_z_blockexu_max_block_ex_units {

  /** {@code (lam x (con unit ()))}: succeeds within a small budget. */
  private static final WitnessSet.PlutusScript VALIDATOR_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  private static final WitnessSet.PlutusScript VALIDATOR_V2 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V2, HexFormat.of().parseHex("450101002499"));

  private static final byte[] SEED = filled(32, 0x42);
  private static final Transaction.Input INPUT_1 = new Transaction.Input(filled(32, 0x0A), 0);
  private static final Transaction.Input INPUT_2 = new Transaction.Input(filled(32, 0x0B), 0);
  private static final Transaction.Input COLLATERAL_1 = new Transaction.Input(filled(32, 0x0C), 0);
  private static final Transaction.Input COLLATERAL_2 = new Transaction.Input(filled(32, 0x0D), 0);

  private static final long MAX_TX_MEM = 10_000_000L;
  private static final long MAX_TX_STEPS = 10_000_000_000L;
  private static final long MAX_BLOCK_MEM = 12_000_000L;
  private static final long MAX_BLOCK_STEPS = 12_000_000_000L;

  private static final ProtocolParams PPARAMS =
      new ProtocolParams(
          0,
          0,
          0,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          MAX_TX_MEM,
          MAX_TX_STEPS,
          0,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          MAX_BLOCK_MEM,
          MAX_BLOCK_STEPS);

  @BeforeEach
  void armDijkstraProjection() {
    System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
    // C5-PP: on by default; the count-only cases are =false.
    System.setProperty("cardano.bean.ratify.enact", "false");
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void reset() {
    System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
    System.clearProperty("cardano.bean.ratify.enact");
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void blockWhoseTransactionsCollectivelyExceedMaxBlockExUnitsIsMonitoredOrEnforcedByPosture() {
    // Each transaction declares 8M mem / 8B steps (<= 10M / 10B maxTxExUnits),
    // but together they declare 16M mem / 16B steps (> 12M / 12B maxBlockExUnits).
    ConwayBlockBody.BlockTransaction tx1 =
        plutusSpendTx(new byte[] {1}, INPUT_1, COLLATERAL_1, 8_000_000L, 8_000_000_000L, true);
    ConwayBlockBody.BlockTransaction tx2 =
        plutusSpendTx(new byte[] {2}, INPUT_2, COLLATERAL_2, 8_000_000L, 8_000_000_000L, true);
    ConwayBlockBody body = new ConwayBlockBody(List.of(tx1, tx2));

    // C5-PP: unset, ratify.enact is ON (the enacted parameters are the validator's), so the rule
    // enforces by default; the cases below pin =false, the escape hatch.
    System.clearProperty("cardano.bean.ratify.enact");
    assertTrue(
        MonitoredRule.BLOCK_EX_UNITS.enforcementConfigured(),
        "BLOCK_EX_UNITS follows the ratify.enact default (on)");
    System.setProperty("cardano.bean.ratify.enact", "false");
    // W4-S302-3: Without ratifyEnact or explicit -Dcardano.bean.blockExUnits.blockEnforce=true,
    // BLOCK_EX_UNITS is count-only by default (NOT in DEFAULT_ENFORCED).
    assertFalse(
        MonitoredRule.BLOCK_EX_UNITS.isEnforced(),
        "BLOCK_EX_UNITS must not be in DEFAULT_ENFORCED when ratify.enact is off");
    BlockValidator countOnlyByDefault = new BlockValidator(baseView(), PPARAMS, -1, true);
    assertTrue(
        countOnlyByDefault.check(10L, body),
        "Default posture without ratifyEnact must count BLOCK_EX_UNITS without rejecting");
    assertEquals(1L, countOnlyByDefault.monitoredJudged(MonitoredRule.BLOCK_EX_UNITS));
    assertEquals(1L, countOnlyByDefault.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));
    assertTrue(
        countOnlyByDefault.monitoredDivergenceDetails(MonitoredRule.BLOCK_EX_UNITS).stream()
            .anyMatch(d -> d.contains("TooManyExUnits")));
    // IF-BLOCKEXU-7: TooManyExUnits is a Phase-1 Bbody rule, not duplicated on phase2Divergences.
    assertEquals(List.of(), countOnlyByDefault.phase2Divergences(body));

    // When ratifyEnact is enabled on an enforcing validator, BLOCK_EX_UNITS rejects with
    // cause=BLOCK_EX_UNITS, names -Dcardano.bean.blockExUnits.blockEnforce=false as the
    // kill-switch,
    // (IF-BLOCKEXU-2, 5, W4-C302-5; CN146: per-tx failures, if any, are reported before it).
    BlockValidator ratifyEnforcing = new BlockValidator(baseView(), PPARAMS, -1, true);
    ratifyEnforcing.setRatifyEnact(true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> ratifyEnforcing.check(10L, body));
    assertTrue(
        rejected.getMessage().contains("TooManyExUnits")
            && rejected.getMessage().contains("cause=BLOCK_EX_UNITS")
            && rejected
                .getMessage()
                .contains("switch=-D" + MonitoredRule.BLOCK_EX_UNITS.property() + "=false"),
        "Expected TooManyExUnits with cause=BLOCK_EX_UNITS and =false kill-switch, got: "
            + rejected.getMessage());
    assertEquals(Optional.of("BLOCK_EX_UNITS"), ratifyEnforcing.lastRejectionCause());
    assertEquals(1, ratifyEnforcing.divergences(10L, body).size());

    // W4-C302-5: MonitoredRule.BLOCK_EX_UNITS.enforcementConfigured() reports true when
    // -Dcardano.bean.ratify.enact=true and the per-rule property is unset.
    System.setProperty("cardano.bean.ratify.enact", "true");
    assertTrue(
        MonitoredRule.BLOCK_EX_UNITS.enforcementConfigured(),
        "BLOCK_EX_UNITS.enforcementConfigured() must reflect cardano.bean.ratify.enact=true");
    System.setProperty("cardano.bean.ratify.enact", "false");

    // Explicit -Dcardano.bean.blockExUnits.blockEnforce=true also enforces even when ratifyEnact is
    // false. CN146: upstream runs LEDGERS before validateExUnits, so the per-tx failure (tx2's
    // BadInputsUTxO) is reported FIRST and TooManyExUnits follows (the verdict is still a reject).
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    assertTrue(MonitoredRule.BLOCK_EX_UNITS.isEnforced());
    Map<Transaction.Input, UtxoEntry> missingInputView = baseView();
    missingInputView.remove(INPUT_2); // tx2 fails BadInputsUTxO in the per-tx loop
    BlockValidator propEnforcing = new BlockValidator(missingInputView, PPARAMS, -1, true);
    List<String> propDivergences = propEnforcing.divergences(10L, body);
    assertEquals(
        2,
        propDivergences.size(),
        "CN146: per-tx BadInputsUTxO first, then TooManyExUnits: " + propDivergences);
    assertTrue(propDivergences.getFirst().contains("input not found in UTxO"));
    assertTrue(propDivergences.getLast().contains("TooManyExUnits"));

    // Explicit kill-switch =false reverts to count-only both when ratifyEnact is false and when
    // ratifyEnact=true / -Dcardano.bean.ratify.enact=true is active (B302-R2, W4-C302-5).
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "false");
    assertFalse(MonitoredRule.BLOCK_EX_UNITS.isEnforced());
    BlockValidator killed = new BlockValidator(baseView(), PPARAMS, -1, true);
    assertEquals(List.of(), killed.divergences(10L, body));
    assertEquals(1L, killed.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));

    System.setProperty("cardano.bean.ratify.enact", "true");
    assertFalse(
        MonitoredRule.BLOCK_EX_UNITS.enforcementConfigured(),
        "Explicit blockEnforce=false must override cardano.bean.ratify.enact=true");
    BlockValidator killedWithRatify = new BlockValidator(baseView(), PPARAMS, -1, true);
    killedWithRatify.setRatifyEnact(true);
    assertTrue(
        assertDoesNotThrow(() -> killedWithRatify.check(10L, body)),
        "Explicit -Dcardano.bean.blockExUnits.blockEnforce=false must prevent refusal even when"
            + " ratifyEnact=true");
    assertEquals(List.of(), killedWithRatify.divergences(10L, body));
    assertEquals(2L, killedWithRatify.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));
    System.setProperty("cardano.bean.ratify.enact", "false");

    // IF-BLOCKEXU-6: is_valid=false transactions count toward maxBlockExUnits, memory-only over and
    // steps-only over are rejected, and Long.MAX_VALUE overflow is refused cleanly.
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    ConwayBlockBody invalidMarkedOver =
        new ConwayBlockBody(
            List.of(
                plutusSpendTx(
                    new byte[] {3}, INPUT_1, COLLATERAL_1, 8_000_000L, 8_000_000_000L, true),
                plutusSpendTx(
                    new byte[] {4}, INPUT_2, COLLATERAL_2, 8_000_000L, 8_000_000_000L, false)));
    assertTrue(
        new BlockValidator(baseView(), PPARAMS, -1, true)
            .divergences(10L, invalidMarkedOver).stream()
                .anyMatch(d -> d.contains("TooManyExUnits")));

    ConwayBlockBody memOnlyOver =
        new ConwayBlockBody(
            List.of(
                plutusSpendTx(
                    new byte[] {5}, INPUT_1, COLLATERAL_1, 6_000_000L, 1_000_000_000L, true),
                plutusSpendTx(
                    new byte[] {6}, INPUT_2, COLLATERAL_2, 6_000_001L, 1_000_000_000L, true)));
    assertTrue(
        new BlockValidator(baseView(), PPARAMS, -1, true)
            .divergences(10L, memOnlyOver).stream().anyMatch(d -> d.contains("TooManyExUnits")));

    ConwayBlockBody stepsOnlyOver =
        new ConwayBlockBody(
            List.of(
                plutusSpendTx(
                    new byte[] {7}, INPUT_1, COLLATERAL_1, 1_000_000L, 6_000_000_000L, true),
                plutusSpendTx(
                    new byte[] {8}, INPUT_2, COLLATERAL_2, 1_000_000L, 6_000_000_001L, true)));
    assertTrue(
        new BlockValidator(baseView(), PPARAMS, -1, true)
            .divergences(10L, stepsOnlyOver).stream().anyMatch(d -> d.contains("TooManyExUnits")));

    ConwayBlockBody overflowBody =
        new ConwayBlockBody(
            List.of(
                plutusSpendTx(
                    new byte[] {9}, INPUT_1, COLLATERAL_1, Long.MAX_VALUE, 1_000_000_000L, true),
                plutusSpendTx(new byte[] {10}, INPUT_2, COLLATERAL_2, 100L, 1_000_000_000L, true)));
    assertTrue(
        new BlockValidator(baseView(), PPARAMS, -1, true)
            .divergences(10L, overflowBody).stream()
                .anyMatch(d -> d.contains("TooManyExUnits") && d.contains("overflow")));
  }

  @Test
  void dijkstraBlockCountsSubTransactionRedeemersTowardMaxBlockExUnitsAtW42() throws Exception {
    Map<Transaction.Input, UtxoEntry> view = baseView();
    // Top declares 7M mem / 7M steps; the sub-transaction declares 7M mem / 7B steps.
    // At W42 getTotalExUnits sums both: 14M mem exceeds the 12M block cap.
    byte[] subBody =
        DijkstraSubTxWire.subTransactionBody(
            INPUT_1.txId(), INPUT_1.index(), keyAddress(), 5_000_000L);
    byte[] subTx =
        DijkstraSubTxWire.tx3(
            subBody, witnessSetWithRedeemer(Blake2b.hash256(subBody), 7_000_000L, 7_000_000_000L));

    Map<Integer, byte[]> topFields = new TreeMap<>();
    topFields.put(0, DijkstraSubTxWire.inputSet(INPUT_2.txId(), INPUT_2.index()));
    topFields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 4_800_000L)));
    topFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    topFields.put(13, DijkstraSubTxWire.inputSet(COLLATERAL_2.txId(), COLLATERAL_2.index()));
    topFields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(subTx)));
    byte[] topBody = DijkstraSubTxWire.body(topFields);
    byte[] hierarchyTx =
        DijkstraSubTxWire.tx3(
            topBody, witnessSetWithRedeemer(Blake2b.hash256(topBody), 7_000_000L, 7_000_000L));

    byte[] rawSingleBlock =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(1)
            .writeEncoded(hierarchyTx)
            .writeNull()
            .writeNull()
            .toByteArray();
    ConwayBlockBody singleHierarchyBlock =
        ConwayBlockBody.decodeNonSegregated(rawSingleBlock, 12, DijkstraTxLevels.INSTANCE);

    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    Transaction.Input input3 = new Transaction.Input(filled(32, 0x0E), 0);
    view.put(
        input3,
        new UtxoEntry(
            5_000_000L, Credential.scriptHash(VALIDATOR_V3.scriptHash()), MultiAsset.EMPTY));
    BlockValidator validator = new BlockValidator(view, PPARAMS, -1, true);
    validator.setSlotTime(new SlotTime(0L, 0L, 1000L, 100_000L));
    var setLeios =
        BlockValidator.class.getDeclaredMethod("setLeiosPrototype", LeiosPrototype.class);
    setLeios.setAccessible(true);
    setLeios.invoke(validator, LeiosPrototype.W42);
    validator.setEnactedProtocolMajor(() -> 12);

    validator.divergences(10L, singleHierarchyBlock);
    assertEquals(
        1L,
        validator.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS),
        "top 7M plus the sub-transaction's 7M is 14M, over the 12M block cap");

    // The same sum is over the block cap, so the second transaction is not phase-2 evaluated.
    ConwayBlockBody.BlockTransaction secondTx =
        plutusSpendTx(new byte[] {0x42}, input3, COLLATERAL_2, 1_000_000L, 1_000_000_000L, false);
    ConwayBlockBody hierarchyThenPlutusBlock =
        new ConwayBlockBody(List.of(singleHierarchyBlock.transactions().getFirst(), secondTx));
    List<String> phase2OnSecondTx = validator.phase2Divergences(hierarchyThenPlutusBlock);
    assertFalse(
        phase2OnSecondTx.stream()
            .anyMatch(d -> d.contains("bean phase-2 VALID but is_valid=false")),
        "the block is already over maxBlockExUnits, so the second transaction is not evaluated: "
            + phase2OnSecondTx);

    // Two top-level hierarchy transactions each declaring 7M mem / 7B steps at the top level
    // sum to 14M / 14B > 12M / 12B maxBlockExUnits and MUST trigger BLOCK_EX_UNITS.
    byte[] hierarchyTx2 =
        DijkstraSubTxWire.tx3(
            topBody, witnessSetWithRedeemer(Blake2b.hash256(topBody), 7_000_000L, 7_000_000_000L));
    byte[] rawTwoTxBlock =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(2)
            .writeEncoded(
                DijkstraSubTxWire.tx3(
                    topBody,
                    witnessSetWithRedeemer(Blake2b.hash256(topBody), 7_000_000L, 7_000_000_000L)))
            .writeEncoded(hierarchyTx2)
            .writeNull()
            .writeNull()
            .toByteArray();
    ConwayBlockBody twoHierarchyBlock =
        ConwayBlockBody.decodeNonSegregated(rawTwoTxBlock, 12, DijkstraTxLevels.INSTANCE);
    List<String> twoTxDivergences = validator.divergences(10L, twoHierarchyBlock);
    assertTrue(
        twoTxDivergences.stream().anyMatch(d -> d.contains("TooManyExUnits")),
        "Expected TooManyExUnits when two top-level hierarchy txs exceed maxBlockExUnits, got: "
            + twoTxDivergences);
  }

  /**
   * The same hierarchy under W36 stays top-only: 7M mem is inside the 12M block cap, and the
   * following Plutus transaction is still phase-2 evaluated.
   */
  @Test
  void dijkstraBlockUnderW36CountsOnlyTheTopTowardMaxBlockExUnits() throws Exception {
    Map<Transaction.Input, UtxoEntry> view = baseView();
    byte[] subBody =
        DijkstraSubTxWire.subTransactionBody(
            INPUT_1.txId(), INPUT_1.index(), keyAddress(), 5_000_000L);
    byte[] subTx =
        DijkstraSubTxWire.tx3(
            subBody, witnessSetWithRedeemer(Blake2b.hash256(subBody), 7_000_000L, 7_000_000_000L));
    Map<Integer, byte[]> topFields = new TreeMap<>();
    topFields.put(0, DijkstraSubTxWire.inputSet(INPUT_2.txId(), INPUT_2.index()));
    topFields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 4_800_000L)));
    topFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    topFields.put(13, DijkstraSubTxWire.inputSet(COLLATERAL_2.txId(), COLLATERAL_2.index()));
    topFields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(subTx)));
    byte[] topBody = DijkstraSubTxWire.body(topFields);
    byte[] hierarchyTx =
        DijkstraSubTxWire.tx3(
            topBody, witnessSetWithRedeemer(Blake2b.hash256(topBody), 7_000_000L, 7_000_000L));
    ConwayBlockBody singleHierarchyBlock =
        ConwayBlockBody.decodeNonSegregated(
            new CborWriter()
                .writeArrayHeader(4)
                .writeNull()
                .writeArrayHeader(1)
                .writeEncoded(hierarchyTx)
                .writeNull()
                .writeNull()
                .toByteArray(),
            12,
            DijkstraTxLevels.INSTANCE);

    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");
    Transaction.Input input3 = new Transaction.Input(filled(32, 0x0E), 0);
    view.put(
        input3,
        new UtxoEntry(
            5_000_000L, Credential.scriptHash(VALIDATOR_V3.scriptHash()), MultiAsset.EMPTY));
    BlockValidator validator = new BlockValidator(view, PPARAMS, -1, true);
    validator.setSlotTime(new SlotTime(0L, 0L, 1000L, 100_000L));
    var setLeios =
        BlockValidator.class.getDeclaredMethod("setLeiosPrototype", LeiosPrototype.class);
    setLeios.setAccessible(true);
    setLeios.invoke(validator, LeiosPrototype.NONE);
    validator.setEnactedProtocolMajor(() -> 12);

    validator.divergences(10L, singleHierarchyBlock);
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.BLOCK_EX_UNITS));

    ConwayBlockBody.BlockTransaction secondTx =
        plutusSpendTx(new byte[] {0x42}, input3, COLLATERAL_2, 1_000_000L, 1_000_000_000L, false);
    List<String> phase2OnSecondTx =
        validator.phase2Divergences(
            new ConwayBlockBody(List.of(singleHierarchyBlock.transactions().getFirst(), secondTx)));
    assertTrue(
        phase2OnSecondTx.stream()
            .anyMatch(d -> d.contains("bean phase-2 VALID but is_valid=false")),
        () -> phase2OnSecondTx.toString());
  }

  @Test
  void phase2DivergencesReportsCollectErrorsOnInvalidMarkedTxAndPassesDijkstraGuards() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    Transaction.Output.OutputDatum inlineDatum =
        new Transaction.Output.OutputDatum(null, new byte[] {0x00});
    view.put(
        INPUT_1,
        new UtxoEntry(
            5_000_000L,
            Credential.scriptHash(VALIDATOR_V2.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            inlineDatum));
    view.put(
        COLLATERAL_1,
        new UtxoEntry(
            5_000_000L,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))),
            MultiAsset.EMPTY));

    // A PlutusV2 script in a transaction carrying a non-zero treasury donation (Conway-only field)
    // fails context translation with TreasuryDonationFieldNotSupported (a Phase-1 CollectErrors
    // failure that rejects on both is_valid=true and is_valid=false arms).
    byte[] txId = Blake2b.hash256(new byte[] {0x55});
    Transaction tx =
        new Transaction(
            txId,
            List.of(INPUT_1),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(4_000_000L))),
            0,
            0,
            1_000_000L, // non-zero treasury donation
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_1), null, 5_000_000L));
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(VALIDATOR_V2),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    1_000_000L,
                    1_000_000_000L)));
    ConwayBlockBody.BlockTransaction invalidMarked =
        new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, false);
    ConwayBlockBody body = new ConwayBlockBody(List.of(invalidMarked));

    // IF-CTX-2: CollectErrors is reported on is_valid=false both when scriptPlanEnforce is true
    // and when scriptPlanEnforce is false (via !r.planValid()).
    BlockValidator validator = new BlockValidator(view, PPARAMS, -1);
    assertTrue(validator.scriptPlanEnforce(), "scriptPlanEnforce defaults to true");
    List<String> phase2Default = validator.phase2Divergences(body);
    assertTrue(
        phase2Default.stream().anyMatch(d -> d.contains("CollectErrors")),
        "Expected CollectErrors on is_valid=false tx when scriptPlanEnforce is true, got: "
            + phase2Default);

    validator.setScriptPlanEnforce(false);
    List<String> phase2PlanOff = validator.phase2Divergences(body);
    assertTrue(
        phase2PlanOff.stream().anyMatch(d -> d.contains("CollectErrors")),
        "Expected CollectErrors on is_valid=false tx even when scriptPlanEnforce is false, got: "
            + phase2PlanOff);

    // IF-CTX-2: PlutusV2 with a Byron output (address header nibble 8) on an is_valid=false tx
    // also fails context translation (ByronTxOutInContext) and reports CollectErrors
    // (!r.planValid()).
    byte[] byronTxId = Blake2b.hash256(new byte[] {0x77});
    byte[] byronAddr = new byte[] {(byte) 0x82, 0x01, 0x02};
    Transaction byronOutTx =
        new Transaction(
            byronTxId,
            List.of(INPUT_1),
            List.of(new Transaction.Output(byronAddr, Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_1), null, 5_000_000L));
    ConwayBlockBody byronOutBody =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    byronOutTx, filled(10, 0), ws, filled(10, 0), null, false)));
    List<String> byronPhase2 = validator.phase2Divergences(byronOutBody);
    assertTrue(
        byronPhase2.stream().anyMatch(d -> d.contains("CollectErrors") && d.contains("Byron")),
        "ByronTxOutInContext on is_valid=false tx must report CollectErrors, got: " + byronPhase2);

    // W4-C302-4: When scriptPlanEnforce=false (plan == null) and cost models are deployed for V1
    // only (leaving V2 undeployed), NoCostModel is still reported as a CollectErrors divergence
    // on both is_valid=false and is_valid=true arms via Result.planInvalid().
    ProtocolParams v1OnlyParams =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            MAX_TX_MEM,
            MAX_TX_STEPS,
            0,
            new CostModels(Map.of(CostModels.PLUTUS_V1, new long[166])),
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            MAX_BLOCK_MEM,
            MAX_BLOCK_STEPS);
    byte[] noCostModelTxId = Blake2b.hash256(new byte[] {0x78});
    Transaction noCostModelTx =
        new Transaction(
            noCostModelTxId,
            List.of(INPUT_1),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_1), null, 5_000_000L));
    ConwayBlockBody noCostModelInvalidBody =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    noCostModelTx, filled(10, 0), ws, filled(10, 0), null, false)));
    BlockValidator noCostModelMonitor = new BlockValidator(view, v1OnlyParams, -1, false);
    noCostModelMonitor.setScriptPlanEnforce(false);
    List<String> noCostModelDivs = noCostModelMonitor.phase2Divergences(noCostModelInvalidBody);
    assertTrue(
        noCostModelDivs.stream()
            .anyMatch(d -> d.contains("CollectErrors") && d.contains("NoCostModel")),
        "NoCostModel with plan==null on is_valid=false tx must report CollectErrors, got: "
            + noCostModelDivs);

    // IF-BLOCKEXU-4 & W4-C302-2: phase2DivergencesOver builds the guarded ScriptPurposePlan.Plan
    // once and passes it to the 7-argument Phase2Validator.evaluateScripts(..., plan) overload,
    // so even with -Dcardano.bean.script-plan.enforce=true, a Dijkstra transaction spending both a
    // Plutus script input and a RequireGuard native script input is accepted by both
    // phase2Divergences and check().
    byte[] guardKeyHash = Blake2b.hash224(vkey);
    Credential guardCred = Credential.keyHash(guardKeyHash);
    byte[] requireGuardCbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(guardKeyHash)
            .toByteArray();
    byte[] prefixedNative = new byte[1 + requireGuardCbor.length];
    System.arraycopy(requireGuardCbor, 0, prefixedNative, 1, requireGuardCbor.length);
    byte[] requireGuardHash = Blake2b.hash224(prefixedNative);
    Transaction.Input guardInput = new Transaction.Input(filled(32, 0x99), 0);
    Map<Transaction.Input, UtxoEntry> guardView = new HashMap<>(baseView());
    guardView.put(
        guardInput,
        new UtxoEntry(5_000_000L, Credential.scriptHash(requireGuardHash), MultiAsset.EMPTY));

    Map<Integer, byte[]> guardBodyFields = new TreeMap<>();
    guardBodyFields.put(
        0,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(INPUT_1.txId())
            .writeUInt(INPUT_1.index())
            .writeArrayHeader(2)
            .writeBytes(guardInput.txId())
            .writeUInt(guardInput.index())
            .toByteArray());
    guardBodyFields.put(
        1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 9_800_000L)));
    guardBodyFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    guardBodyFields.put(13, DijkstraSubTxWire.inputSet(COLLATERAL_1.txId(), COLLATERAL_1.index()));
    guardBodyFields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(guardKeyHash)
            .toByteArray());
    byte[] guardBodyBytes = DijkstraSubTxWire.body(guardBodyFields);
    byte[] guardTxId = Blake2b.hash256(guardBodyBytes);
    Transaction guardTx =
        new Transaction(
            guardTxId,
            List.of(INPUT_1, guardInput),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(9_800_000L))),
            200_000L,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_1), null, 5_000_000L));
    WitnessSet guardWs =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, guardTxId))),
            List.of(
                new WitnessSet.NativeScriptWitness(
                    requireGuardHash, new NativeScript.RequireGuard(guardCred), requireGuardCbor)),
            List.of(),
            List.of(),
            List.of(VALIDATOR_V3),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    1_000_000L,
                    1_000_000_000L)));
    ConwayBlockBody guardBlockBody =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    guardTx, guardBodyBytes, guardWs, filled(10, 0), null, true)));
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "true");
    BlockValidator enforcingGuardValidator = new BlockValidator(guardView, PPARAMS, -1, true);
    enforcingGuardValidator.setEnactedProtocolMajor(() -> 12);
    enforcingGuardValidator.setPhase2Enforce(true);
    assertEquals(
        List.of(),
        enforcingGuardValidator.phase2Divergences(guardBlockBody),
        "phase2DivergencesOver must pass guarded plan to 7-arg Phase2Validator.evaluateScripts");
    assertTrue(
        assertDoesNotThrow(() -> enforcingGuardValidator.check(10L, guardBlockBody)),
        "BlockValidator.check must accept guarded RequireGuard transaction when"
            + " -Dcardano.bean.script-plan.enforce=true (W4-C302-2)");
  }

  @Test
  void x20ClosureIsExemptFromBlockRefScriptSizeAndBlockExUnitsCaps() throws Exception {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>(baseView());
    Transaction.Input refIn = new Transaction.Input(filled(32, 0xEE), 0);
    Credential keyCred = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(refIn, new UtxoEntry(5_000_000L, keyCred, MultiAsset.EMPTY, VALIDATOR_V2));

    // Closure transactions: each references refIn (VALIDATOR_V2 > 1 byte cap) and declares 8M mem
    // / 8B steps (sum 16M / 16B > 12M / 12B maxBlockExUnits).
    ConwayBlockBody.BlockTransaction tx1 =
        plutusSpendTxWithRef(
            new byte[] {10}, INPUT_1, COLLATERAL_1, refIn, 8_000_000L, 8_000_000_000L);
    ConwayBlockBody.BlockTransaction tx2 =
        plutusSpendTxWithRef(
            new byte[] {11}, INPUT_2, COLLATERAL_2, refIn, 8_000_000L, 8_000_000_000L);
    ConwayBlockBody closureBody = new ConwayBlockBody(List.of(tx1, tx2));
    ConwayBlockBody emptyRankingBody = new ConwayBlockBody(List.of());

    ProtocolParams strictRefCapParams =
        PPARAMS.withRefScriptCaps(ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET, 1L);
    System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "true");

    BlockValidator validator = new BlockValidator(view, strictRefCapParams, -1, true);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setRatifyEnact(true);
    validator.setEpochOfSlot(slot -> slot / 100L);

    Class<?> certifiedClass = Class.forName("com.zw3rk.bean.node.BranchClosures$Certified");
    Constructor<?> certifiedCtor =
        certifiedClass.getDeclaredConstructor(
            EbFoldingBlockSink.Announced.class, List.class, ConwayBlockBody.class);
    certifiedCtor.setAccessible(true);

    Class<?> timingClass = Class.forName("com.zw3rk.bean.node.MultiPeerGateTiming");
    Method judgeBranch =
        BlockValidator.class.getDeclaredMethod(
            "judgeBranchFromLiveTip", List.class, List.class, timingClass);
    judgeBranch.setAccessible(true);

    // Case 1: Closure announced in the same epoch as the certifying block (!step.alone()).
    Object certifiedSameEpoch =
        certifiedCtor.newInstance(
            new EbFoldingBlockSink.Announced(105L, filled(32, 0xAB)),
            List.of(new byte[] {(byte) 0xA0}),
            closureBody);
    BlockValidator.BranchBlock rankingBlock =
        new BlockValidator.BranchBlock(110L, filled(32, 0xCD), emptyRankingBody);
    BlockValidator.BranchJudgement sameEpochJudgement =
        (BlockValidator.BranchJudgement)
            judgeBranch.invoke(validator, List.of(rankingBlock), List.of(certifiedSameEpoch), null);
    assertEquals(
        List.of(),
        sameEpochJudgement.phase1(),
        "Endorser Block closure in same epoch must not be subject to ranking-block"
            + " BodyRefScriptsSizeTooBig or TooManyExUnits caps");

    // Case 2: Closure announced in the epoch before the certifying block (step.alone() == true).
    BlockValidator validatorAlone = new BlockValidator(view, strictRefCapParams, -1, true);
    validatorAlone.setEnactedProtocolMajor(() -> 12);
    validatorAlone.setRatifyEnact(true);
    validatorAlone.setEpochOfSlot(slot -> slot / 100L);
    Object certifiedPrevEpoch =
        certifiedCtor.newInstance(
            new EbFoldingBlockSink.Announced(95L, filled(32, 0xAC)),
            List.of(new byte[] {(byte) 0xA0}),
            closureBody);
    BlockValidator.BranchJudgement prevEpochJudgement =
        (BlockValidator.BranchJudgement)
            judgeBranch.invoke(
                validatorAlone, List.of(rankingBlock), List.of(certifiedPrevEpoch), null);
    assertEquals(
        List.of(),
        prevEpochJudgement.phase1(),
        "Endorser Block closure judged alone across epoch boundary must not be subject to"
            + " ranking-block BodyRefScriptsSizeTooBig or TooManyExUnits caps");

    // Case 3 (W4-C302-5): The certifying ranking block ITSELF is still subject to
    // BodyRefScriptsSizeTooBig and TooManyExUnits caps when judged next to an EB closure.
    BlockValidator validatorRankingCapped = new BlockValidator(view, strictRefCapParams, -1, true);
    validatorRankingCapped.setEnactedProtocolMajor(() -> 12);
    validatorRankingCapped.setRatifyEnact(true);
    validatorRankingCapped.setEpochOfSlot(slot -> slot / 100L);
    Object emptyCertified =
        certifiedCtor.newInstance(
            new EbFoldingBlockSink.Announced(105L, filled(32, 0xAD)), List.of(), emptyRankingBody);
    BlockValidator.BranchBlock overCapRankingBlock =
        new BlockValidator.BranchBlock(110L, filled(32, 0xCE), new ConwayBlockBody(List.of(tx1)));
    BlockValidator.BranchJudgement rankingCappedJudgement =
        (BlockValidator.BranchJudgement)
            judgeBranch.invoke(
                validatorRankingCapped,
                List.of(overCapRankingBlock),
                List.of(emptyCertified),
                null);
    assertTrue(
        rankingCappedJudgement.phase1().stream()
            .anyMatch(d -> d.contains("BodyRefScriptsSizeTooBig")),
        "Ranking block next to an EB closure must still enforce BodyRefScriptsSizeTooBig, got: "
            + rankingCappedJudgement.phase1());
  }

  /**
   * W4-C303-9/10: this used to pin the retired W36 folded-only arm — a transaction the folds claim
   * but the projection does not judge was phase-1-checked count-only, its pool registration kept
   * out of the leg's pool union, and the boundary leg accepted. Upstream judges every transaction it
   * applies, so the claimed transaction is now judged like any other: its registration is in the
   * union, the unticked boundary that changes that pool leaves the leg unjudgeable (refused under
   * ENFORCE, never silently accepted), and the same-epoch leg loads that pool's state and refuses
   * the registration for its missing pool-operator witness.
   */
  @Test
  void w42ClaimedPoolRegistrationIsJudgedLikeAnyOtherAtTheBoundaryAndInTheEpoch() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
    TxLevelProjection w42Levels = DijkstraTxLevels.of(LeiosPrototype.W42);
    // The retired W36 split as a test double: the folds claim the single-level witness-novelty
    // guarded tx, but judgesRawParts is foldsAsLevels (false here).
    TxLevelProjection foldedOnly =
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return w42Levels.isHierarchy(rawBody);
          }

          @Override
          public List<TxLevelProjection.TxLevel> levelsOf(byte[] rawBody) {
            return w42Levels.levelsOf(rawBody);
          }

          @Override
          public boolean judgesRawParts(byte[] rawBody, byte[] rawWitnessSet) {
            return w42Levels.foldsAsLevels(rawBody);
          }

          @Override
          public boolean claimsRawParts(byte[] rawBody, byte[] rawWitnessSet) {
            return w42Levels.claimsRawParts(rawBody, rawWitnessSet);
          }
        };
    TxLevelProjection.arm(foldedOnly);

    byte[] poolId = filled(28, 0x33);
    byte[] vrfKeyHash = filled(32, 0x44);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, rewardAccount, 1, 28);

    // Pool registration cert: [3, poolId, vrfKeyHash, pledge, cost, margin, rewardAccount,
    // poolOwners, relays, poolMetadata]
    byte[] poolRegCert =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(10)
            .writeUInt(3)
            .writeBytes(poolId)
            .writeBytes(vrfKeyHash)
            .writeUInt(0)
            .writeUInt(0)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(1)
            .writeBytes(rewardAccount)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeNull()
            .toByteArray();

    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT_1.txId(), INPUT_1.index()));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 4_800_000L)));
    fields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    fields.put(4, poolRegCert);
    fields.put(13, DijkstraSubTxWire.inputSet(COLLATERAL_1.txId(), COLLATERAL_1.index()));
    fields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(VALIDATOR_V3.scriptHash())
            .toByteArray());
    byte[] guardedBody = DijkstraSubTxWire.body(fields);
    // The guard script itself is witnessed (key 7), so UTXOW, in upstream's order (missing
    // scripts before the needed vkey witnesses, HC41/L5), reaches the pool operator's witness.
    byte[] guardingWitness =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(guardedBody)))
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1_000_000L)
            .writeUInt(1_000_000_000L)
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(VALIDATOR_V3.cbor())
            .toByteArray();
    byte[] guardedTx = DijkstraSubTxWire.tx3(guardedBody, guardingWitness);
    byte[] rawBlock =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(1)
            .writeEncoded(guardedTx)
            .writeNull()
            .writeNull()
            .toByteArray();
    ConwayBlockBody block = ConwayBlockBody.decodeNonSegregated(rawBlock, 12, w42Levels);

    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(INPUT_1, ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(keyAddress(), 5_000_000L)));
    view.put(
        COLLATERAL_1, ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(keyAddress(), 5_000_000L)));

    BlockValidator validator = new BlockValidator(view, PPARAMS, -1, true);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setEpochOfSlot(slot -> slot / 100L);
    String poolIdHex = HexFormat.of().formatHex(poolId);
    List<Set<String>> queriedOpenLegPools = new ArrayList<>();
    validator.setValidationCertStateSource(
        (credentials, pools) -> {
          queriedOpenLegPools.add(Set.copyOf(pools));
          return CertState.EMPTY;
        });
    validator.setTickedLedger(
        new TickedLedgerView.Source() {
          @Override
          public long currentEpoch() {
            return 0L;
          }

          @Override
          public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
            return Optional.empty();
          }

          @Override
          public Set<String> poolsChangedAtBoundary(long newEpoch) {
            return Set.of(poolIdHex);
          }
        });

    // 1. Unticked boundary path (boundaryViews at slot 100L, epoch 1L > stateEpoch 0L): the
    //    registration is judged, and the transition changes that pool, so the leg is not judged.
    List<String> divergences = validator.divergences(100L, block);
    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(
        divergences.get(0).contains("NOT JUDGED") && divergences.get(0).contains("registers a pool"),
        "the claimed PoolRegister is judged, so the unticked boundary leg is unjudgeable: "
            + divergences);

    // 2. Same-epoch openLeg path (slot 10L, epoch 0L == stateEpoch 0L, W4-C302-5): the leg loads
    //    the registered pool's certificate state, as for any judged registration.
    queriedOpenLegPools.clear();
    List<String> sameEpochDivergences = validator.divergences(10L, block);
    // Judged, the registration needs its pool operator's key witness (upstream UTXOW witnesses the
    // pool id of a PoolRegister), which the fixture does not carry: refused, not silently accepted.
    assertEquals(1, sameEpochDivergences.size(), sameEpochDivergences.toString());
    assertTrue(
        sameEpochDivergences
            .get(0)
            .contains("missing required vkey witness(es) " + poolIdHex),
        sameEpochDivergences.toString());
    assertEquals(
        List.of(Set.of(poolIdHex)),
        queriedOpenLegPools,
        "openLeg validationCertStateSource.snapshot names the claimed PoolRegister's pool; got"
            + " divergences "
            + sameEpochDivergences);
  }

  @Test
  void blockWithinMaxBlockExUnitsIsAccepted() {
    Map<Transaction.Input, UtxoEntry> view = baseView();
    // Each transaction declares 5M mem / 5B steps; total 10M mem / 10B steps <= 12M / 12B
    // maxBlockExUnits.
    ConwayBlockBody.BlockTransaction tx1 =
        plutusSpendTx(new byte[] {1}, INPUT_1, COLLATERAL_1, 5_000_000L, 5_000_000_000L, true);
    ConwayBlockBody.BlockTransaction tx2 =
        plutusSpendTx(new byte[] {2}, INPUT_2, COLLATERAL_2, 5_000_000L, 5_000_000_000L, true);
    ConwayBlockBody body = new ConwayBlockBody(List.of(tx1, tx2));

    BlockValidator enforcing = new BlockValidator(view, PPARAMS, -1, true);
    enforcing.setPhase2Enforce(true);
    enforcing.setRatifyEnact(true);
    assertDoesNotThrow(() -> enforcing.check(10L, body));
    assertEquals(List.of(), enforcing.phase2Divergences(body));

    // Exact boundary: 6M + 6M == 12M == MAX_BLOCK_MEM and 6B + 6B == 12B == MAX_BLOCK_STEPS.
    ConwayBlockBody exactCapBody =
        new ConwayBlockBody(
            List.of(
                plutusSpendTx(
                    new byte[] {3}, INPUT_1, COLLATERAL_1, 6_000_000L, 6_000_000_000L, true),
                plutusSpendTx(
                    new byte[] {4}, INPUT_2, COLLATERAL_2, 6_000_000L, 6_000_000_000L, true)));
    BlockValidator exactEnforcing = new BlockValidator(baseView(), PPARAMS, -1, true);
    exactEnforcing.setPhase2Enforce(true);
    exactEnforcing.setRatifyEnact(true);
    assertDoesNotThrow(() -> exactEnforcing.check(10L, exactCapBody));
    assertEquals(List.of(), exactEnforcing.phase2Divergences(exactCapBody));
  }

  private static Map<Transaction.Input, UtxoEntry> baseView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    Credential scriptCred = Credential.scriptHash(VALIDATOR_V3.scriptHash());
    Credential keyCred = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(INPUT_1, new UtxoEntry(5_000_000L, scriptCred, MultiAsset.EMPTY));
    view.put(INPUT_2, new UtxoEntry(5_000_000L, scriptCred, MultiAsset.EMPTY));
    view.put(COLLATERAL_1, new UtxoEntry(5_000_000L, keyCred, MultiAsset.EMPTY));
    view.put(COLLATERAL_2, new UtxoEntry(5_000_000L, keyCred, MultiAsset.EMPTY));
    return view;
  }

  private static ConwayBlockBody.BlockTransaction plutusSpendTx(
      byte[] idSeed,
      Transaction.Input spent,
      Transaction.Input collateral,
      long mem,
      long steps,
      boolean valid) {
    return plutusSpendTxWithRef(idSeed, spent, collateral, null, mem, steps, valid);
  }

  private static ConwayBlockBody.BlockTransaction plutusSpendTxWithRef(
      byte[] idSeed,
      Transaction.Input spent,
      Transaction.Input collateral,
      Transaction.Input refInput,
      long mem,
      long steps) {
    return plutusSpendTxWithRef(idSeed, spent, collateral, refInput, mem, steps, true);
  }

  private static ConwayBlockBody.BlockTransaction plutusSpendTxWithRef(
      byte[] idSeed,
      Transaction.Input spent,
      Transaction.Input collateral,
      Transaction.Input refInput,
      long mem,
      long steps,
      boolean valid) {
    byte[] txId = Blake2b.hash256(idSeed);
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateral), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            refInput == null ? List.of() : List.of(refInput),
            -1,
            -1,
            List.of(),
            List.of());
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(),
            List.of(VALIDATOR_V3),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, mem, steps)));
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  private static byte[] witnessSetWithRedeemer(byte[] bodyId, long mem, long steps) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(steps)
        .writeUInt(7)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(VALIDATOR_V3.cbor())
        .toByteArray();
  }

  private static byte[] keyAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
