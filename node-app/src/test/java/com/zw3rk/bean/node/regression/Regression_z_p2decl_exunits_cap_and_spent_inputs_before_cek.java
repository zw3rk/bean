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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Z-P2DECL: {@link BlockValidator} runs {@code phase2DivergencesOver} and {@code dijkstraPhase2}
 * before the Phase-1 pass. Two invariants must hold on that path:
 *
 * <ol>
 *   <li>A transaction whose redeemers declare execution units exceeding {@code maxTxExUnits} must
 *       not enter the CEK machine under the attacker-declared budget (which can be {@code
 *       Long.MAX_VALUE} steps); instead, phase-2 skips CEK evaluation for that transaction and
 *       Phase-1 rejects the block immediately with {@code ExUnitsTooBigUTxO} (matching {@code
 *       Cardano.Ledger.Alonzo.Rules.Utxo.validateExUnitsTooBigUTxO} running in {@code UTXO} before
 *       {@code UTXOS}).
 *   <li>As transactions in a block are stepped through {@code phase2DivergencesOver} and {@code
 *       produceLevels}, spent inputs ({@code inputs()} when {@code valid}, {@code
 *       collateral().inputs()} when {@code !valid}) must be removed from the working UTxO view
 *       before created outputs are added, so subsequent transactions in the same block cannot
 *       re-resolve and re-execute a Plutus script on an already-spent input.
 * </ol>
 */
final class Regression_z_p2decl_exunits_cap_and_spent_inputs_before_cek {

  private static final WitnessSet.PlutusScript VALIDATOR =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  private static final WitnessSet.PlutusScript OMEGA =
      v3Script("(program 1.0.0 (lam ctx [(lam x [x x]) (lam x [x x])]))");

  private static final byte[] SEED = filled(32, 0x42);
  private static final Transaction.Input SCRIPT_INPUT = new Transaction.Input(filled(32, 0x0A), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(filled(32, 0x0C), 0);
  private static final Transaction.Input SUB_SCRIPT_INPUT =
      new Transaction.Input(filled(32, 0x0D), 0);
  private static final Transaction.Input TOP_KEY_INPUT = new Transaction.Input(filled(32, 0x0E), 0);

  private static final long MAX_MEM = 14_000_000L;
  private static final long MAX_STEPS = 10_000_000_000L;
  private static final ProtocolParams PPARAMS =
      new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, MAX_MEM, MAX_STEPS);

  @BeforeEach
  void armDijkstraProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void reset() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  private static WitnessSet.PlutusScript v3Script(String program) {
    UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  @Test
  void hugeDeclaredExUnitsSkipsCekAndFailsFastWithExUnitsTooBigUtxo() throws Exception {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        SCRIPT_INPUT,
        new UtxoEntry(5_000_000L, Credential.scriptHash(OMEGA.scriptHash()), MultiAsset.EMPTY));
    view.put(
        COLLATERAL_INPUT,
        new UtxoEntry(
            5_000_000L,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))),
            MultiAsset.EMPTY));

    byte[] txId = Blake2b.hash256(new byte[] {0x71});
    Transaction tx =
        new Transaction(
            txId,
            List.of(SCRIPT_INPUT),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(5_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_INPUT), null, 0));
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(),
            List.of(OMEGA),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    MAX_MEM,
                    Long.MAX_VALUE)));
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    tx, filled(10, 0), ws, filled(10, 0), null, true)));

    BlockValidator enforcing = new BlockValidator(view, PPARAMS, -1, true);
    enforcing.setPhase2Enforce(true);

    ExecutorService exec =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "z-p2decl-cek-probe");
              t.setDaemon(true);
              return t;
            });
    try {
      Future<ValidationException> future =
          exec.submit(
              () -> assertThrows(ValidationException.class, () -> enforcing.check(10L, body)));
      ValidationException rejected;
      try {
        rejected = future.get(3, TimeUnit.SECONDS);
      } catch (TimeoutException spunInCek) {
        future.cancel(true);
        throw new AssertionError(
            "BlockValidator.check spun in CEK under Long.MAX_VALUE steps instead of skipping"
                + " phase-2 CEK when redeemers exceed maxTxExUnits",
            spunInCek);
      } catch (ExecutionException e) {
        throw new AssertionError("Unexpected exception from BlockValidator.check", e.getCause());
      }
      assertTrue(
          rejected.getMessage().contains("ExUnitsTooBigUTxO"),
          "Expected ExUnitsTooBigUTxO from Phase-1 but got: " + rejected.getMessage());
    } finally {
      exec.shutdownNow();
    }
  }

  @Test
  void spentInputsAndCollateralInputsAreRemovedFromPhase2WorkingView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        SCRIPT_INPUT,
        new UtxoEntry(2_000_000L, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));
    view.put(
        COLLATERAL_INPUT,
        new UtxoEntry(5_000_000L, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));

    // 1. Two valid transactions spending the same SCRIPT_INPUT: tx 0 spends and removes
    // SCRIPT_INPUT from working, so tx 1 sees SCRIPT_INPUT is absent (resolved=false) and does not
    // re-execute VALIDATOR in the CEK machine.
    ConwayBlockBody.BlockTransaction tx0 =
        plutusSpend(Blake2b.hash256(new byte[] {1}), SCRIPT_INPUT, 1_000_000L, true);
    ConwayBlockBody.BlockTransaction tx1 =
        plutusSpend(Blake2b.hash256(new byte[] {2}), SCRIPT_INPUT, 1_000_000L, true);
    BlockValidator monitor = new BlockValidator(view, PPARAMS, -1);
    List<String> divergences = monitor.phase2Divergences(new ConwayBlockBody(List.of(tx0, tx1)));
    assertEquals(
        1,
        divergences.size(),
        "Second spend of already-spent SCRIPT_INPUT must not resolve in working view: "
            + divergences);
    assertTrue(
        divergences.get(0).contains("resolved=false"),
        "Expected spent input to be unresolved in working view for tx1: " + divergences.get(0));

    // 2. An invalid transaction (!valid) spends COLLATERAL_INPUT; a subsequent transaction
    // attempting to spend COLLATERAL_INPUT sees it removed from the working view.
    Transaction invalidTx =
        new Transaction(
            Blake2b.hash256(new byte[] {3}),
            List.of(SCRIPT_INPUT),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(2_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_INPUT), null, 5_000_000L));
    ConwayBlockBody.BlockTransaction invalidBt =
        new ConwayBlockBody.BlockTransaction(
            invalidTx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, false);
    ConwayBlockBody.BlockTransaction spendCollateral =
        plutusSpend(Blake2b.hash256(new byte[] {4}), COLLATERAL_INPUT, 1_000_000L, true);
    List<String> collDivergences =
        monitor.phase2Divergences(new ConwayBlockBody(List.of(invalidBt, spendCollateral)));
    assertEquals(
        1,
        collDivergences.size(),
        "Spend of collateral input already consumed by an invalid tx must not resolve: "
            + collDivergences);
    assertTrue(
        collDivergences.get(0).contains("resolved=false"),
        "Expected consumed collateral input to be unresolved: " + collDivergences.get(0));
  }

  @Test
  void dijkstraProduceLevelsRemovesSpentInputsFromWorkingView() throws Exception {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        SUB_SCRIPT_INPUT,
        new UtxoEntry(
            2_000_000L,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))),
            MultiAsset.EMPTY));
    view.put(
        TOP_KEY_INPUT,
        new UtxoEntry(
            2_000_000L,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))),
            MultiAsset.EMPTY));

    // Build a W41 hierarchy whose sub-transaction spends SUB_SCRIPT_INPUT and top spends
    // TOP_KEY_INPUT. Both inputs are key-locked so the first hierarchy is independently valid;
    // it is followed by a Conway Plutus transaction attempting to spend
    // SUB_SCRIPT_INPUT again.
    byte[] subBody =
        DijkstraSubTxWire.subTransactionBody(
            SUB_SCRIPT_INPUT.txId(), SUB_SCRIPT_INPUT.index(), keyAddress(), 2_000_000L);
    byte[] subTx = DijkstraSubTxWire.tx3(subBody, vkeyWitnessSet(Blake2b.hash256(subBody)));
    Map<Integer, byte[]> topFields = new TreeMap<>();
    topFields.put(0, DijkstraSubTxWire.inputSet(TOP_KEY_INPUT.txId(), TOP_KEY_INPUT.index()));
    topFields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 1_800_000L)));
    topFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    topFields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(subTx)));
    byte[] topBody = DijkstraSubTxWire.body(topFields);
    byte[] hierarchyTx = DijkstraSubTxWire.tx3(topBody, vkeyWitnessSet(Blake2b.hash256(topBody)));

    // Second tx in the block tries to spend SUB_SCRIPT_INPUT with VALIDATOR.
    byte[] secondTx = rawPlutusSpend(SUB_SCRIPT_INPUT);

    byte[] rawBlock =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(2)
            .writeEncoded(hierarchyTx)
            .writeEncoded(secondTx)
            .writeNull()
            .writeNull()
            .toByteArray();
    ConwayBlockBody block =
        ConwayBlockBody.decodeNonSegregated(rawBlock, 12, DijkstraTxLevels.INSTANCE);

    BlockValidator validator = new BlockValidator(view, PPARAMS, -1);
    var setLeios =
        BlockValidator.class.getDeclaredMethod("setLeiosPrototype", LeiosPrototype.class);
    setLeios.setAccessible(true);
    setLeios.invoke(validator, LeiosPrototype.W42);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));

    List<String> divergences = validator.phase2Divergences(block);
    assertEquals(
        1,
        divergences.size(),
        "produceLevels must remove SUB_SCRIPT_INPUT from working view after hierarchy: "
            + divergences);
    assertTrue(
        divergences.get(0).contains("resolved=false"),
        "Expected SUB_SCRIPT_INPUT to be unresolved after hierarchy spent it: "
            + divergences.get(0));

    // Also verify that an invalid transaction (!valid) naming SCRIPT_INPUT as a regular spending
    // input (and consuming COLLATERAL_INPUT) leaves SCRIPT_INPUT intact in the working view for a
    // subsequent valid transaction.
    Map<Transaction.Input, UtxoEntry> invalidView = new HashMap<>();
    invalidView.put(
        SCRIPT_INPUT,
        new UtxoEntry(2_000_000L, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));
    invalidView.put(
        COLLATERAL_INPUT,
        new UtxoEntry(5_000_000L, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));
    Transaction invalidTx =
        new Transaction(
            Blake2b.hash256(new byte[] {3}),
            List.of(SCRIPT_INPUT),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(2_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL_INPUT), null, 5_000_000L));
    ConwayBlockBody.BlockTransaction invalidBt =
        new ConwayBlockBody.BlockTransaction(
            invalidTx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, false);
    ConwayBlockBody.BlockTransaction spendScriptAfterInvalid =
        plutusSpend(Blake2b.hash256(new byte[] {5}), SCRIPT_INPUT, 1_000_000L, true);
    BlockValidator invalidMonitor = new BlockValidator(invalidView, PPARAMS, -1);
    assertEquals(
        List.of(),
        invalidMonitor.phase2Divergences(
            new ConwayBlockBody(List.of(invalidBt, spendScriptAfterInvalid))),
        "Regular spending input of an invalid tx must remain unspent in working view");
  }

  @Test
  void dijkstraHierarchyHugeDeclaredExUnitsSkipsCekAndFailsFastWithExUnitsTooBigUtxo()
      throws Exception {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        SUB_SCRIPT_INPUT,
        new UtxoEntry(2_000_000L, Credential.scriptHash(OMEGA.scriptHash()), MultiAsset.EMPTY));
    view.put(
        SCRIPT_INPUT,
        new UtxoEntry(2_000_000L, Credential.scriptHash(OMEGA.scriptHash()), MultiAsset.EMPTY));
    view.put(
        TOP_KEY_INPUT,
        new UtxoEntry(
            2_000_000L,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))),
            MultiAsset.EMPTY));
    view.put(
        COLLATERAL_INPUT,
        new UtxoEntry(
            5_000_000L,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED))),
            MultiAsset.EMPTY));

    // 1. Sub-transaction carries OMEGA with Long.MAX_VALUE mem and steps while the top level is
    // vkey-only. W42-5-R1 counts that total as LEIOS_SUBTX_EXUNITS on the block path and does not
    // throw. The opt-in property still refuses with ExUnitsTooBigUTxO. Either way the CEK machine
    // must not run.
    byte[] subBody =
        DijkstraSubTxWire.subTransactionBody(
            SUB_SCRIPT_INPUT.txId(), SUB_SCRIPT_INPUT.index(), keyAddress(), 2_000_000L);
    byte[] subTxWithHugeRedeemer =
        DijkstraSubTxWire.tx3(subBody, omegaHugeRedeemerWitnessSet(Blake2b.hash256(subBody)));
    Map<Integer, byte[]> vkeyTopFields = new TreeMap<>();
    vkeyTopFields.put(0, DijkstraSubTxWire.inputSet(TOP_KEY_INPUT.txId(), TOP_KEY_INPUT.index()));
    vkeyTopFields.put(
        1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 1_800_000L)));
    vkeyTopFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    vkeyTopFields.put(
        13, DijkstraSubTxWire.inputSet(COLLATERAL_INPUT.txId(), COLLATERAL_INPUT.index()));
    vkeyTopFields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(subTxWithHugeRedeemer)));
    byte[] vkeyTopBody = DijkstraSubTxWire.body(vkeyTopFields);
    byte[] subOnlyHierarchyTx =
        DijkstraSubTxWire.tx3(vkeyTopBody, vkeyWitnessSet(Blake2b.hash256(vkeyTopBody)));
    ConwayBlockBody subOnlyBlock =
        ConwayBlockBody.decodeNonSegregated(
            new CborWriter()
                .writeArrayHeader(4)
                .writeNull()
                .writeArrayHeader(1)
                .writeEncoded(subOnlyHierarchyTx)
                .writeNull()
                .writeNull()
                .toByteArray(),
            12,
            DijkstraTxLevels.INSTANCE);

    // 2. Top level of the W41 hierarchy also spends SCRIPT_INPUT (locked by OMEGA) with
    // Long.MAX_VALUE mem and steps: dijkstraPhase2 must skip CEK via exceedsMaxTxExUnits(params,
    // decoded, generation) and Phase-1 must reject with ExUnitsTooBigUTxO.
    Map<Integer, byte[]> topFields = new TreeMap<>();
    topFields.put(0, DijkstraSubTxWire.inputSet(SCRIPT_INPUT.txId(), SCRIPT_INPUT.index()));
    topFields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 1_800_000L)));
    topFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    topFields.put(
        13, DijkstraSubTxWire.inputSet(COLLATERAL_INPUT.txId(), COLLATERAL_INPUT.index()));
    topFields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(subTxWithHugeRedeemer)));
    byte[] topBody = DijkstraSubTxWire.body(topFields);
    byte[] hierarchyTx =
        DijkstraSubTxWire.tx3(topBody, omegaHugeRedeemerWitnessSet(Blake2b.hash256(topBody)));
    ConwayBlockBody block =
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

    // 3. Single-level transaction spending SCRIPT_INPUT with Long.MAX_VALUE mem and steps must also
    // skip CEK and fail fast with ExUnitsTooBigUTxO.
    Map<Integer, byte[]> singleFields = new TreeMap<>();
    singleFields.put(0, DijkstraSubTxWire.inputSet(SCRIPT_INPUT.txId(), SCRIPT_INPUT.index()));
    singleFields.put(
        1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 1_800_000L)));
    singleFields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    singleFields.put(
        13, DijkstraSubTxWire.inputSet(COLLATERAL_INPUT.txId(), COLLATERAL_INPUT.index()));
    byte[] singleBody = DijkstraSubTxWire.body(singleFields);
    byte[] singleTx =
        DijkstraSubTxWire.tx3(singleBody, omegaHugeRedeemerWitnessSet(Blake2b.hash256(singleBody)));
    ConwayBlockBody singleBlock =
        ConwayBlockBody.decodeNonSegregated(
            new CborWriter()
                .writeArrayHeader(4)
                .writeNull()
                .writeArrayHeader(1)
                .writeEncoded(singleTx)
                .writeNull()
                .writeNull()
                .toByteArray(),
            12,
            DijkstraTxLevels.INSTANCE);

    BlockValidator enforcing = w42Validator(view);
    String exUnitsProperty = MonitoredRule.LEIOS_SUBTX_EXUNITS.property();
    System.clearProperty(exUnitsProperty);

    ExecutorService exec =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "z-p2decl-sub-cek-probe");
              t.setDaemon(true);
              return t;
            });
    try {
      // A copied UTxO: a successful check spends inputs the later refusals still need.
      BlockValidator counted = w42Validator(new HashMap<>(view));
      Future<Boolean> countedFuture =
          exec.submit(() -> assertDoesNotThrow(() -> counted.check(10L, subOnlyBlock)));
      try {
        countedFuture.get(3, TimeUnit.SECONDS);
      } catch (TimeoutException spunInCek) {
        countedFuture.cancel(true);
        throw new AssertionError(
            "BlockValidator.check spun in CEK on a sub-transaction redeemer over maxTxExUnits",
            spunInCek);
      } catch (ExecutionException e) {
        throw new AssertionError(
            "Unexpected exception from sub-transaction ExUnits check", e.getCause());
      }
      assertEquals(1L, counted.monitoredJudged(MonitoredRule.LEIOS_SUBTX_EXUNITS));
      assertEquals(1L, counted.monitoredDivergenceCount(MonitoredRule.LEIOS_SUBTX_EXUNITS));

      System.setProperty(exUnitsProperty, "true");
      try {
        BlockValidator enforcedSubtx = w42Validator(new HashMap<>(view));
        Future<ValidationException> subOnlyFuture =
            exec.submit(
                () ->
                    assertThrows(
                        ValidationException.class, () -> enforcedSubtx.check(10L, subOnlyBlock)));
        ValidationException subOnlyRejected;
        try {
          subOnlyRejected = subOnlyFuture.get(3, TimeUnit.SECONDS);
        } catch (TimeoutException spunInCek) {
          subOnlyFuture.cancel(true);
          throw new AssertionError(
              "BlockValidator.check spun in CEK on a sub-transaction redeemer over maxTxExUnits",
              spunInCek);
        } catch (ExecutionException e) {
          throw new AssertionError(
              "Unexpected exception from enforced sub-transaction ExUnits check", e.getCause());
        }
        assertTrue(
            subOnlyRejected.getMessage().contains("ExUnitsTooBigUTxO"),
            "an enforced sub-transaction total still refuses with ExUnitsTooBigUTxO, got: "
                + subOnlyRejected.getMessage());
      } finally {
        System.clearProperty(exUnitsProperty);
      }

      // C5-PP: with -Dcardano.bean.ratify.enact on by default, the BBODY TooManyExUnits rule
      // (BLOCK_EX_UNITS, an overflowing total here) enforces on an enforcing validator and refuses
      // these blocks first, also before any CEK step. That rule is pinned by
      // Regression_z_blockexu_max_block_ex_units; this test pins the transaction-level rule, so the
      // block-level one is count-only for the rest of it, as it was by default before C5-PP.
      Future<ValidationException> blockLevel =
          exec.submit(
              () ->
                  assertThrows(
                      ValidationException.class,
                      () -> w42Validator(new HashMap<>(view)).check(10L, block)));
      ValidationException blockLevelRejected;
      try {
        blockLevelRejected = blockLevel.get(3, TimeUnit.SECONDS);
      } catch (TimeoutException spunInCek) {
        blockLevel.cancel(true);
        throw new AssertionError(
            "BlockValidator.check spun in CEK under the BLOCK_EX_UNITS default", spunInCek);
      } catch (ExecutionException e) {
        throw new AssertionError("Unexpected exception from BlockValidator.check", e.getCause());
      }
      assertTrue(
          blockLevelRejected.getMessage().contains("TooManyExUnits"),
          "the default refuses the overflowing block at the block level: "
              + blockLevelRejected.getMessage());
      System.setProperty(MonitoredRule.BLOCK_EX_UNITS.property(), "false");

      Future<ValidationException> future =
          exec.submit(
              () -> assertThrows(ValidationException.class, () -> enforcing.check(10L, block)));
      ValidationException rejected;
      try {
        rejected = future.get(3, TimeUnit.SECONDS);
      } catch (TimeoutException spunInCek) {
        future.cancel(true);
        throw new AssertionError(
            "BlockValidator.check spun in CEK on W41 hierarchy under Long.MAX_VALUE ExUnits",
            spunInCek);
      } catch (ExecutionException e) {
        throw new AssertionError("Unexpected exception from BlockValidator.check", e.getCause());
      }
      assertTrue(
          rejected.getMessage().contains("ExUnitsTooBigUTxO"),
          "Expected ExUnitsTooBigUTxO from Phase-1 on W41 hierarchy but got: "
              + rejected.getMessage());

      Future<ValidationException> singleFuture =
          exec.submit(
              () ->
                  assertThrows(ValidationException.class, () -> enforcing.check(10L, singleBlock)));
      ValidationException singleRejected;
      try {
        singleRejected = singleFuture.get(3, TimeUnit.SECONDS);
      } catch (TimeoutException spunInCek) {
        singleFuture.cancel(true);
        throw new AssertionError(
            "BlockValidator.check spun in CEK on single-level tx under Long.MAX_VALUE ExUnits",
            spunInCek);
      } catch (ExecutionException e) {
        throw new AssertionError(
            "Unexpected exception from single-level BlockValidator.check", e.getCause());
      }
      assertTrue(
          singleRejected.getMessage().contains("ExUnitsTooBigUTxO"),
          "Expected ExUnitsTooBigUTxO from Phase-1 on single-level tx but got: "
              + singleRejected.getMessage());
    } finally {
      System.clearProperty(MonitoredRule.LEIOS_SUBTX_EXUNITS.property());
      System.clearProperty(MonitoredRule.BLOCK_EX_UNITS.property());
      exec.shutdownNow();
    }
  }

  private static BlockValidator w42Validator(Map<Transaction.Input, UtxoEntry> utxo)
      throws Exception {
    BlockValidator validator = new BlockValidator(utxo, PPARAMS, -1, true);
    var setLeios =
        BlockValidator.class.getDeclaredMethod("setLeiosPrototype", LeiosPrototype.class);
    setLeios.setAccessible(true);
    setLeios.invoke(validator, LeiosPrototype.W42);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));
    validator.setPhase2Enforce(true);
    return validator;
  }

  private static byte[] omegaHugeRedeemerWitnessSet(byte[] bodyId) {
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
        .writeUInt(Long.MAX_VALUE)
        .writeUInt(Long.MAX_VALUE)
        .writeUInt(7)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(OMEGA.cbor())
        .toByteArray();
  }

  private static ConwayBlockBody.BlockTransaction plutusSpend(
      byte[] txId, Transaction.Input input, long budget, boolean valid) {
    Transaction tx =
        new Transaction(
            txId,
            List.of(input),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(1_000_000L))),
            0);
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(VALIDATOR),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    budget,
                    budget)));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), witnesses, filled(10, 0), null, valid);
  }

  private static byte[] rawPlutusSpend(Transaction.Input input) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(input.txId(), input.index()));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), 1_800_000L)));
    fields.put(2, new CborWriter().writeUInt(200_000L).toByteArray());
    byte[] body = DijkstraSubTxWire.body(fields);
    byte[] bodyId = Blake2b.hash256(body);
    byte[] witnesses =
        new CborWriter()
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
            .writeUInt(1_000_000L)
            .writeUInt(1_000_000L)
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(VALIDATOR.cbor())
            .toByteArray();
    return DijkstraSubTxWire.tx3(body, witnesses);
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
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
