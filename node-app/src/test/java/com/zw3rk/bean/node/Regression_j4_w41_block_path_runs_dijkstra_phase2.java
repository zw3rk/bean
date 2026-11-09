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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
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
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * J4, Plutus V4 step L6: on the block path a rc-2026w41 Dijkstra transaction the Conway decoder
 * keeps as raw parts — a {@code sub_transactions} hierarchy, or a witness set with a guarding
 * redeemer — gets phase 2, and its hierarchy is judged by phase 1 instead of deferred. Below W42
 * the phase-2 pass skips it, and the witness decoder refuses a guarding redeemer (tag 6), so
 * phase 1 does not judge it.
 *
 * <p><b>The rule.</b> UTXOS collects the top-level transaction's Plutus scripts and runs them: a
 * collection failure is {@code CollectErrors} whatever {@code is_valid}; a script failing under
 * {@code is_valid = true} is {@code ValidationTagMismatch FailedUnexpectedly}, every script passing
 * under {@code is_valid = false} is {@code PassedUnexpectedly} (cardano-ledger pin {@code
 * a8202cd7f3}, {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143-156,
 * :206-216}, called for Dijkstra at {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/
 * Utxos.hs:248}; {@code cardano-ledger-conway-1.22.1.0} {@code Babbage/Rules/Utxos.hs:177-193,
 * :245-267}). Only the top level's scripts are collected ({@code
 * plutusScriptsWithContextDijkstraStAnnTx}, pin {@code Dijkstra/UTxO.hs:238-250}, {@code 505fa722}
 * {@code :258-270}). A guarding redeemer {@code [6, ix]} is a {@code DijkstraGuarding} purpose (pin
 * {@code Dijkstra/Scripts.hs:177}) whose script is PlutusV4, which runs from rc-2026w41 only
 * ({@code 505fa722} {@code Dijkstra/Scripts.hs:485}).
 *
 * <p>The guard script is upstream's compiled example ({@code
 * libs/cardano-ledger-core/testlib/Test/Cardano/Ledger/Plutus/Examples.hs} at {@code 505fa722}):
 * {@code purposeIsWellformedNoDatum} PlutusV4 passes as a top-level guard, {@code
 * alwaysFailsNoDatum} PlutusV4 fails. It is a reference script on a reference input, since a block
 * built here is decoded under the unarmed generation, which has no witness-set key 8.
 */
final class Regression_j4_w41_block_path_runs_dijkstra_phase2 {

  /** {@code purposeIsWellformedNoDatum SPlutusV4}, ScriptHash {@code c17ef442…}. */
  private static final WitnessSet.PlutusScript WELLFORMED =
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

  /** {@code alwaysFailsNoDatum SPlutusV4}. */
  private static final WitnessSet.PlutusScript FAILS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a45"
                      + "32601200328009805000a50024928d280375400499319801a49035054350049a931"));

  /** {@code (lam x (con unit ()))} PlutusV3: succeeds whatever it is applied to. */
  private static final WitnessSet.PlutusScript V3_SUCCEEDS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5A);
  private static final long SLOT = 4_242L;

  /** Spent by the sub level. */
  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA8);

  /** Spent by the top level. */
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB8);

  /** The top level's collateral. */
  private static final byte[] INPUT_C = DijkstraSubTxWire.filled(32, 0xC8);

  /** Spent by the second transaction of a two-spend block, so it does not spend {@link #INPUT_B}. */
  private static final byte[] INPUT_D = DijkstraSubTxWire.filled(32, 0xD8);

  /** Carries the guard script as a reference script, one per guard script. */
  private static final byte[] REF_WELLFORMED = DijkstraSubTxWire.filled(32, 0xE1);

  private static final byte[] REF_FAILS = DijkstraSubTxWire.filled(32, 0xE2);

  private static final long TWO_ADA = 2_000_000L;
  private static final long TOP_OUT = 1_800_000L;
  private static final long FEE = 200_000L;
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  @BeforeEach
  void armTheDijkstraProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  // ---- phase 2 under rc-2026w41 ---------------------------------------------------------------

  @Test
  void missingHierarchyRolesAreReportedAsUnjudged() {
    ConwayBlockBody body = block(List.of(hierarchy(FAILS, true, null)), List.of());
    for (byte[] missing : List.of(REF_FAILS, INPUT_A, INPUT_C)) {
      Map<Transaction.Input, UtxoEntry> view = seededView();
      view.remove(new Transaction.Input(missing, 0));
      BlockValidator validator = new BlockValidator(view, pparams(), -1, false);
      validator.setLeiosPrototype(LeiosPrototype.W42);
      validator.setEnactedProtocolMajor(() -> 12);
      validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));
      List<String> outcomes = validator.phase2Divergences(body);
      assertEquals(1, outcomes.size(), outcomes.toString());
      assertTrue(outcomes.getFirst().contains("NOT JUDGED"), outcomes.toString());
    }
  }

  /** (−) A hierarchy whose top-level guard fails, carried as is_valid: flagged. */
  @Test
  void aHierarchyWhoseTopLevelGuardFailsIsFlagged() {
    byte[] tx = hierarchy(FAILS, true, null);
    List<String> divergences = phase2(LeiosPrototype.W42, block(List.of(tx), List.of()));

    assertEquals(1, divergences.size(), divergences.toString());
    String id = HexFormat.of().formatHex(Blake2b.hash256(topBody(FAILS, true, null)));
    assertTrue(divergences.get(0).startsWith(id), divergences.get(0));
    assertTrue(divergences.get(0).contains("INVALID but is_valid=true"), divergences.get(0));
  }

  /** (−) The same, refused by a phase-2-enforcing validator. */
  @Test
  void aPhase2EnforcingValidatorRefusesThatBlock() {
    BlockValidator validator = validator(LeiosPrototype.W42);
    validator.setPhase2Enforce(true);
    ConwayBlockBody body = block(List.of(hierarchy(FAILS, true, null)), List.of());

    long before = BlockValidator.dijkstraPhase2RefusalCount();
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
    assertTrue(refused.getMessage().contains("INVALID but is_valid=true"), refused.getMessage());
    assertTrue(BlockValidator.dijkstraPhase2RefusalCount() > before);
  }

  /** (−) A single-level transaction with a guarding redeemer whose guard fails: flagged. */
  @Test
  void aSingleLevelGuardThatFailsIsFlagged() {
    List<String> divergences =
        phase2(LeiosPrototype.W42, block(List.of(singleLevel(FAILS, true)), List.of()));

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("INVALID but is_valid=true"), divergences.get(0));
  }

  /** (−) The guard has no redeemer: a collection failure, flagged whatever is_valid says. */
  @Test
  void aGuardWithoutItsRedeemerIsACollectError() {
    List<String> divergences =
        phase2(LeiosPrototype.W42, block(List.of(hierarchy(WELLFORMED, false, null)), List.of()));

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("CollectErrors"), divergences.get(0));
    assertTrue(divergences.get(0).contains("NO_REDEEMER GUARD#0"), divergences.get(0));
  }

  /** (−) Every script passes but the block marks the hierarchy chain-invalid: flagged. */
  @Test
  void aPassingHierarchyMarkedChainInvalidIsFlagged() {
    List<String> divergences =
        phase2(LeiosPrototype.W42, block(List.of(hierarchy(WELLFORMED, true, null)), List.of(0)));

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("VALID but is_valid=false"), divergences.get(0));
  }

  /**
   * (+) The valid neighbours: the passing guard, top level and single level, is no divergence. The
   * single level spends {@link #INPUT_D}; both transactions spending {@link #INPUT_B} is a double
   * spend, which phase 2 reports as an incomplete input rather than a passing guard.
   */
  @Test
  void aPassingGuardIsNoDivergence() {
    assertEquals(
        List.of(),
        phase2(
            LeiosPrototype.W42,
            block(
                List.of(
                    hierarchy(WELLFORMED, true, null), singleLevel(WELLFORMED, true, INPUT_D)),
                List.of())));
  }

  /**
   * (+) An accepted hierarchy's outputs enter the working view: a later transaction of the block
   * spends the top level's output, locked by a PlutusV3 script, and resolves it.
   */
  @Test
  void aLaterPlutusSpendOfAHierarchysOutputResolves() {
    byte[] tx = hierarchy(WELLFORMED, true, V3_SUCCEEDS.scriptHash());
    byte[] spend = v3Spend(Blake2b.hash256(topBody(WELLFORMED, true, V3_SUCCEEDS.scriptHash())));

    assertEquals(List.of(), phase2(LeiosPrototype.W42, block(List.of(tx, spend), List.of())));
  }

  // ---- below W42 ------------------------------------------------------------------------------

  /** (+) Below W42 the phase-2 pass skips the raw-parts transaction, as before. */
  @Test
  void belowW42TheRawPartsTransactionIsSkipped() {
    ConwayBlockBody body =
        block(List.of(hierarchy(FAILS, true, null), singleLevel(FAILS, true)), List.of());
    assertEquals(List.of(), phase2(LeiosPrototype.NONE, body));
  }

  // ---- phase 1 of the hierarchy ---------------------------------------------------------------

  /**
   * (−) Under rc-2026w41 the hierarchy judge types the guarding redeemer and judges the hierarchy
   * (no divergence); below W42 the decoder refuses redeemer tag 6, a NOT JUDGED divergence.
   */
  @Test
  void theHierarchyJudgeJudgesTheGuardUnderW41AndRefusesItBelowW42() {
    ConwayBlockBody body = block(List.of(hierarchy(WELLFORMED, true, null)), List.of());
    BlockValidator w41 = new BlockValidator(seededView(), null, -1, true);
    w41.setLeiosPrototype(LeiosPrototype.W42);
    assertEquals(List.of(), w41.divergences(SLOT, body));

    BlockValidator preW42 = new BlockValidator(seededView(), null, -1, true);
    preW42.setLeiosPrototype(LeiosPrototype.NONE);
    List<String> refused = preW42.divergences(SLOT, body);
    assertEquals(1, refused.size(), refused.toString());
    // Below W42 the witness decoder refuses redeemer tag 6 (a933aca5f, as the ledger-dijkstra
    // Regression_j4_w41_guarding_redeemer_is_judged pins), so the block is not judged.
    assertTrue(refused.get(0).contains("NOT JUDGED"), refused.get(0));
    assertTrue(refused.get(0).contains("unknown redeemer tag 6"), refused.get(0));
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static List<String> phase2(LeiosPrototype generation, ConwayBlockBody body) {
    return validator(generation).phase2Divergences(body);
  }

  private static BlockValidator validator(LeiosPrototype generation) {
    BlockValidator validator = new BlockValidator(seededView(), pparams(), -1, false);
    validator.setLeiosPrototype(generation);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));
    return validator;
  }

  /**
   * The variant-E PlutusV3 cost model for PlutusV3 and PlutusV4 (the whole named vector, so no
   * builtin of the example scripts is priced past name 250); every other limit wide.
   */
  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 16_384, 0, Ratio.ZERO, 150, 5_000, 3, MEM, STEPS, 0, new CostModels(models));
  }

  /**
   * A hierarchy: the top level spends {@code B} into 1.8 ada (to the key address, or to {@code
   * outputScript}'s address) plus the fee, pledges {@code C}, is guarded by {@code guard} (a
   * reference script on a reference input) and carries its guarding redeemer when {@code
   * withRedeemer}; its one sub level spends {@code A} into 2 ada.
   */
  private static byte[] hierarchy(
      WitnessSet.PlutusScript guard, boolean withRedeemer, byte[] outputScript) {
    byte[] top = topBody(guard, withRedeemer, outputScript);
    return DijkstraSubTxWire.tx3(top, witnesses(Blake2b.hash256(top), withRedeemer));
  }

  private static byte[] topBody(
      WitnessSet.PlutusScript guard, boolean withRedeemer, byte[] outputScript) {
    byte[] sub = DijkstraSubTxWire.subTransactionBody(INPUT_A, 0, address(), TWO_ADA);
    Map<Integer, byte[]> fields = guardedFields(guard, outputScript);
    fields.put(
        23,
        DijkstraSubTxWire.subTransactionSet(
            List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub), false)))));
    return DijkstraSubTxWire.body(fields);
  }

  /** The same top level, with no sub-transaction, spending {@link #INPUT_B}. */
  private static byte[] singleLevel(WitnessSet.PlutusScript guard, boolean withRedeemer) {
    return singleLevel(guard, withRedeemer, INPUT_B);
  }

  /** As {@link #singleLevel(WitnessSet.PlutusScript, boolean)}, spending {@code spend}. */
  private static byte[] singleLevel(
      WitnessSet.PlutusScript guard, boolean withRedeemer, byte[] spend) {
    byte[] body = DijkstraSubTxWire.body(guardedFields(guard, null, spend));
    return DijkstraSubTxWire.tx3(body, witnesses(Blake2b.hash256(body), withRedeemer));
  }

  private static Map<Integer, byte[]> guardedFields(
      WitnessSet.PlutusScript guard, byte[] outputScript) {
    return guardedFields(guard, outputScript, INPUT_B);
  }

  private static Map<Integer, byte[]> guardedFields(
      WitnessSet.PlutusScript guard, byte[] outputScript, byte[] spend) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(spend, 0));
    fields.put(
        1,
        DijkstraSubTxWire.outputs(
            DijkstraSubTxWire.txOut(
                outputScript == null ? address() : scriptAddress(outputScript), TOP_OUT)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    fields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(guard.scriptHash())
            .toByteArray());
    fields.put(18, DijkstraSubTxWire.inputSet(guard == FAILS ? REF_FAILS : REF_WELLFORMED, 0));
    return fields;
  }

  /**
   * A later Conway-shaped transaction spending {@code txId#0}, locked by {@link #V3_SUCCEEDS}, with
   * its redeemer, the script and collateral {@code C}.
   */
  private static byte[] v3Spend(byte[] txId) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(txId, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_600_000L)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    byte[] body = DijkstraSubTxWire.body(fields);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .writeUInt(5)
            .writeEncoded(redeemer(0, 0))
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(V3_SUCCEEDS.cbor())
            .toByteArray();
    return DijkstraSubTxWire.tx3(body, witnesses);
  }

  /** The vkey witness of {@link #SEED} over {@code bodyId}, and the guarding redeemer if asked. */
  private static byte[] witnesses(byte[] bodyId, boolean guardingRedeemer) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(guardingRedeemer ? 2 : 1)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(bodyId));
    if (guardingRedeemer) {
      w.writeUInt(5).writeEncoded(redeemer(6, 0));
    }
    return w.toByteArray();
  }

  private static byte[] vkeyWitnesses(byte[] bodyId) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** {@code {[tag, index]: [I 0, [MEM, STEPS]]}}. */
  private static byte[] redeemer(int tag, int index) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeUInt(index)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(MEM)
        .writeUInt(STEPS)
        .toByteArray();
  }

  /**
   * {@code prototype-2026w35} {@code block_body = [invalid_transactions / nil, [* transaction],
   * nil, nil]}, decoded as a Dijkstra ranking block body.
   */
  private static ConwayBlockBody block(List<byte[]> transactions, List<Integer> invalid) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.size());
    for (byte[] tx : transactions) {
      txs.writeEncoded(tx);
    }
    CborWriter w = new CborWriter().writeArrayHeader(4);
    if (invalid.isEmpty()) {
      w.writeNull();
    } else {
      w.writeArrayHeader(invalid.size());
      for (int index : invalid) {
        w.writeUInt(index);
      }
    }
    byte[] bytes = w.writeEncoded(txs.toByteArray()).writeNull().writeNull().toByteArray();
    return ConwayBlockBody.decodeNonSegregated(bytes, 12, DijkstraTxLevels.INSTANCE);
  }

  /** A key-locked enterprise address of {@link #SEED}'s key. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /** A script-locked enterprise address. */
  private static byte[] scriptAddress(byte[] scriptHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x70;
    System.arraycopy(scriptHash, 0, addr, 1, 28);
    return addr;
  }

  /** {@code A}, {@code B}, {@code C} at the key address, and the two reference inputs. */
  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_A, 0), twoAda);
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    view.put(new Transaction.Input(INPUT_C, 0), twoAda);
    view.put(new Transaction.Input(INPUT_D, 0), twoAda);
    Credential key = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(
        new Transaction.Input(REF_WELLFORMED, 0),
        new UtxoEntry(TWO_ADA, key, MultiAsset.EMPTY, WELLFORMED));
    view.put(
        new Transaction.Input(REF_FAILS, 0), new UtxoEntry(TWO_ADA, key, MultiAsset.EMPTY, FAILS));
    return view;
  }
}
