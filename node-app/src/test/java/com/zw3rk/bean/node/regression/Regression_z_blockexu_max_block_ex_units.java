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
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Z-BLOCKEXU &amp; Z-CTXERRP2:
 *
 * <ol>
 *   <li>{@code Cardano.Ledger.Alonzo.Rules.Bbody.validateExUnits} ({@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:158-176, 221}, re-used in Conway
 *       and Dijkstra {@code Bbody.hs:370}) enforces {@code pointWiseExUnits (<=) totalExUnits
 *       maxBlockExUnits} across all transactions in a block, failing with {@code TooManyExUnits}. A
 *       block whose individual transactions each satisfy {@code maxTxExUnits} but whose cumulative
 *       declared {@code ExUnits} exceed {@code maxBlockExUnits} must be rejected by {@link
 *       BlockValidator}.
 *   <li>{@link BlockValidator} defaults {@code scriptPlanEnforce = true}, so {@code
 *       phase2DivergencesOver} must enforce the script-purpose plan and its {@code CollectErrors}
 *       translation guards (e.g. {@code TreasuryDonationFieldNotSupported} on a PlutusV2 script)
 *       even when the transaction is marked {@code is_valid = false}.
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
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void reset() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void blockWhoseTransactionsCollectivelyExceedMaxBlockExUnitsIsRejectedWithTooManyExUnits() {
    Map<Transaction.Input, UtxoEntry> view = baseView();
    // Each transaction declares 8M mem / 8B steps (<= 10M / 10B maxTxExUnits),
    // but together they declare 16M mem / 16B steps (> 12M / 12B maxBlockExUnits).
    ConwayBlockBody.BlockTransaction tx1 =
        plutusSpendTx(new byte[] {1}, INPUT_1, COLLATERAL_1, 8_000_000L, 8_000_000_000L, true);
    ConwayBlockBody.BlockTransaction tx2 =
        plutusSpendTx(new byte[] {2}, INPUT_2, COLLATERAL_2, 8_000_000L, 8_000_000_000L, true);
    ConwayBlockBody body = new ConwayBlockBody(List.of(tx1, tx2));

    BlockValidator enforcing = new BlockValidator(view, PPARAMS, -1, true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> enforcing.check(10L, body));
    assertTrue(
        rejected.getMessage().contains("TooManyExUnits"),
        "Expected TooManyExUnits rejection when cumulative block ExUnits exceed maxBlockExUnits,"
            + " but got: "
            + rejected.getMessage());

    List<String> phase2 = enforcing.phase2Divergences(body);
    assertTrue(
        phase2.stream().anyMatch(d -> d.contains("TooManyExUnits")),
        "Expected TooManyExUnits in phase2Divergences, but got: " + phase2);
  }

  @Test
  void dijkstraBlockWithSubTransactionExUnitsExceedingMaxBlockExUnitsIsRejectedUnderW41()
      throws Exception {
    Map<Transaction.Input, UtxoEntry> view = baseView();
    // Top tx declares 7M mem / 7B steps; sub-tx declares 7M mem / 7B steps.
    // Neither exceeds maxTxExUnits (10M / 10B), but their sum is 14M / 14B > maxBlockExUnits (12M /
    // 12B).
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
            topBody, witnessSetWithRedeemer(Blake2b.hash256(topBody), 7_000_000L, 7_000_000_000L));

    byte[] rawBlock =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(1)
            .writeEncoded(hierarchyTx)
            .writeNull()
            .writeNull()
            .toByteArray();
    ConwayBlockBody block =
        ConwayBlockBody.decodeNonSegregated(rawBlock, 12, DijkstraTxLevels.INSTANCE);

    BlockValidator validator = new BlockValidator(view, PPARAMS, -1, true);
    var setLeios =
        BlockValidator.class.getDeclaredMethod("setLeiosPrototype", LeiosPrototype.class);
    setLeios.setAccessible(true);
    setLeios.invoke(validator, LeiosPrototype.W41);
    validator.setEnactedProtocolMajor(() -> 12);

    List<String> phase2 = validator.phase2Divergences(block);
    assertTrue(
        phase2.stream().anyMatch(d -> d.contains("TooManyExUnits")),
        "Expected TooManyExUnits when top + sub-transaction ExUnits exceed maxBlockExUnits, got: "
            + phase2);
  }

  @Test
  void phase2DivergencesReportsCollectErrorsOnInvalidMarkedTxWhenScriptPlanEnforceIsDefaultOn() {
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

    BlockValidator validator = new BlockValidator(view, PPARAMS, -1);
    assertTrue(validator.scriptPlanEnforce(), "scriptPlanEnforce defaults to true");
    List<String> phase2 = validator.phase2Divergences(body);
    assertFalse(
        phase2.isEmpty(),
        "A CollectErrors [BadTranslation] on an is_valid=false tx must be reported as a phase-2"
            + " divergence when scriptPlanEnforce is true");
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
    assertDoesNotThrow(() -> enforcing.check(10L, body));
    assertEquals(List.of(), enforcing.phase2Divergences(body));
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
            new Transaction.Collateral(List.of(collateral), null, 0));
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
