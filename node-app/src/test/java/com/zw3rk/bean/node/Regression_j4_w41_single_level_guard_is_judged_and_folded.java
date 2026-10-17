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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * J4, the single-level shape: under rc-2026w41 a transaction without {@code sub_transactions} whose
 * witness set carries a guarding redeemer, or PlutusV4 witness scripts (key 8), is judged by phase
 * 1 on the block path and folded by the σ, UTxO and collateral-fee folds, like any other
 * transaction of the era. The Conway decoder keeps it as raw parts, and before this every one of
 * those paths skipped it: phase 1 judged nothing, the folds applied nothing, and the σ-fold census
 * counted a drop that kept forging vetoed. Under the w36 line phase 1 is count-only by default on
 * the untyped guard ({@link BlockHierarchyJudge#w36GuardPhase1MonitoredCount()}). The σ and UTxO
 * folds apply the body: magic-164 adopted one such transaction, and dropping it quarantines
 * forging. Guarding-redeemer phase-2 evaluation requires W41.
 *
 * <p><b>The rule.</b> BBODY runs LEDGERS over every transaction of the block (cardano-ledger pin
 * {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:358-366}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code Dijkstra/Rules/Bbody.hs:342-345}), and the top level's
 * UTXO runs UTXOS and then updates the UTxO state, spending the inputs and creating the outputs, or
 * on {@code is_valid = false} taking the collateral (pin {@code Dijkstra/Rules/Utxo.hs:456-457},
 * {@code Babbage.updateUTxOState}; relays {@code Dijkstra/Rules/Utxo.hs:284-285}, {@code
 * updateUTxOStateByTxValidity}). A guarding redeemer is a redeemer like the others ({@code [6, ix]}
 * = {@code DijkstraGuarding}, pin {@code Dijkstra/Scripts.hs:177}, relays {@code :158}, {@code
 * 505fa722} {@code :181}), and key 8 is one more source of witness scripts from rc-2026w41 ({@code
 * 505fa722} {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}); neither changes how
 * the transaction is applied. Both need PlutusV4, which runs only from rc-2026w41 ({@code
 * eraMaxLanguage = PlutusV4}, {@code 505fa722} {@code Dijkstra/Scripts.hs:485}; {@code PlutusV3} at
 * the pin {@code :469} and at the relays {@code :367}), so the owner's ruling of 2026-10-14 keeps
 * phase 1, and the typing of the guard, on the w36 line.
 *
 * <p>W41 cannot be armed yet, so the generation reaches the folds and the judge through {@link
 * DijkstraTxLevels#of} and {@link BlockValidator#setLeiosPrototype}.
 */
final class Regression_j4_w41_single_level_guard_is_judged_and_folded {

  /** {@code purposeIsWellformedNoDatum SPlutusV4} (upstream example at {@code 505fa722}). */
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

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5B);
  private static final long SLOT = 4_243L;

  /** Spent by the guarded transaction. */
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB9);

  /** Its collateral. */
  private static final byte[] INPUT_C = DijkstraSubTxWire.filled(32, 0xC9);

  /** Carries the guard script as a reference script. */
  private static final byte[] REF_WELLFORMED = DijkstraSubTxWire.filled(32, 0xE3);

  /** The σ fixture's addresses: the spent output's and the created output's stake. */
  private static final byte[] SPENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x14, 0x74);

  private static final byte[] OUT_ADDRESS = DijkstraSubTxWire.baseAddress(0x15, 0x75);
  private static final Credential SPENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x74));
  private static final Credential OUT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x75));

  private static final long TWO_ADA = 2_000_000L;
  private static final long OUT = 1_800_000L;
  private static final long FEE = 200_000L;
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  private static final TxLevelProjection W41 = DijkstraTxLevels.of(LeiosPrototype.W41);
  private static final TxLevelProjection W36 = DijkstraTxLevels.of(LeiosPrototype.W36);

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  // ---- phase 1 on the block path --------------------------------------------------------------

  /**
   * (−) A single-level guarded transaction whose guard script is provided nowhere is refused by
   * phase 1 ({@code MissingScriptWitnessesUTXOW}), not skipped.
   */
  @Test
  void phaseOneJudgesASingleLevelGuardedTransaction() {
    byte[] tx = guarded(address(), false, false);
    List<String> divergences = phase1(LeiosPrototype.W41, W41, block(List.of(tx), List.of()));

    assertEquals(1, divergences.size(), divergences.toString());
    String id = HexFormat.of().formatHex(Blake2b.hash256(guardedBody(address(), false)));
    assertTrue(divergences.get(0).startsWith(id), divergences.get(0));
    assertFalse(divergences.get(0).contains("NOT JUDGED"), divergences.get(0));
    assertFalse(divergences.get(0).contains("deferred"), divergences.get(0));
  }

  /**
   * (+) An accepted single-level guarded transaction is applied to the leg's view: a later
   * transaction of the block spends its output and resolves it. With the guard script as a
   * reference script and as a PlutusV4 witness script (key 8).
   */
  @Test
  void anAcceptedSingleLevelGuardedTransactionIsAppliedForTheNextTransaction() {
    for (boolean key8 : List.of(false, true)) {
      byte[] tx = guarded(address(), !key8, key8);
      byte[] spend = spend(Blake2b.hash256(guardedBody(address(), !key8)));
      assertEquals(
          List.of(),
          phase1(LeiosPrototype.W41, W41, block(List.of(tx, spend), List.of())),
          key8 ? "key 8" : "reference script");
    }
  }

  /**
   * (+) Under w36 phase 1 is count-only by default on the untyped guard. The fold claims the body
   * ({@code claimsRawParts}); any phase-1 refusal is counted ({@link
   * BlockHierarchyJudge#w36GuardPhase1MonitoredCount()}) without refusing a block the chain already
   * adopted.
   */
  @Test
  void underW36PhaseOneSkipsItAsBefore() {
    BlockHierarchyJudge.resetW36GuardPhase1MonitoredCountForTest();
    byte[] body = guardedBody(address(), false);
    byte[] witness = guardingWitness(body, false);
    assertTrue(W36.claimsRawParts(body, witness), "the fold claims the adopted body");
    assertFalse(W36.judgesRawParts(body, witness), "phase 1 does not judge the untyped guard");
    assertEquals(
        List.of(),
        phase1(
            LeiosPrototype.W36,
            W36,
            block(List.of(DijkstraSubTxWire.tx3(body, witness)), List.of())),
        "count-only by default: no refusal");
    assertEquals(
        1L,
        BlockHierarchyJudge.w36GuardPhase1MonitoredCount(),
        "phase-1 refusal on W36 guarded tx is counted");
  }

  // ---- the σ fold -----------------------------------------------------------------------------

  /** (−) The σ fold folds the transaction: its spend, its output and its fee, no census drop. */
  @Test
  void theSigmaFoldFoldsIt() {
    LedgerState state = sigmaFold(W41, guarded(OUT_ADDRESS, true, false));

    assertTrue(state.sigmaFoldCensus().clean(), state.sigmaFoldCensus().statusLine());
    assertEquals(TWO_ADA, state.utxoStakeOf(SPENT_STAKE), "the spend left σ, the collateral not");
    assertEquals(OUT, state.utxoStakeOf(OUT_STAKE), "the output is in σ");
    assertEquals(FEE, state.pots().orElseThrow().fees(), "the fee is taken");
  }

  /**
   * (+) Under w36 the σ fold applies the body and does not count a drop. The guard stays untyped:
   * this is the same apply path as {@link #theSigmaFoldFoldsIt}, not a PlutusV4 execution.
   */
  @Test
  void underW36TheSigmaFoldAppliesTheBody() {
    LedgerState state = sigmaFold(W36, guarded(OUT_ADDRESS, true, false));

    assertTrue(state.sigmaFoldCensus().clean(), state.sigmaFoldCensus().statusLine());
    assertEquals(TWO_ADA, state.utxoStakeOf(SPENT_STAKE), "the spend left σ, the collateral not");
    assertEquals(OUT, state.utxoStakeOf(OUT_STAKE), "the output is in σ");
    assertEquals(FEE, state.pots().orElseThrow().fees(), "the fee is taken");
  }

  // ---- the UTxO and collateral-fee folds ------------------------------------------------------

  /** (−) The UTxO fold spends the input and creates the output under the body's id. */
  @Test
  void theUtxoFoldAppliesIt() {
    byte[] tx = guarded(address(), true, false);
    byte[] id = Blake2b.hash256(guardedBody(address(), true));

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(List.of(tx), List.of()), W41);

    assertEquals(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(INPUT_B, 0)), diff.toString());
    assertTrue(diff.get(new UtxoKey(id, 0)) instanceof UtxoLookup.Present, diff.toString());
    assertEquals(2, diff.size(), diff.toString());
  }

  /**
   * (−) Chain-invalid, the UTxO fold takes its collateral and the collateral-fee fold records the
   * forfeited coin.
   */
  @Test
  void chainInvalidItsCollateralIsTaken() {
    ConwayBlockBody body = block(List.of(guarded(address(), true, false)), List.of(0));

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(body, W41);
    assertEquals(Map.of(new UtxoKey(INPUT_C, 0), UtxoLookup.TOMBSTONE), diff);

    CollateralFeeRecorder.Balances balances =
        CollateralFeeRecorder.balances(body, W41, input -> OptionalLong.of(TWO_ADA));
    assertEquals(1, balances.fees().size(), balances.toString());
    assertEquals(TWO_ADA, balances.fees().get(0).coin());
  }

  /** (+) Under w36 the UTxO fold applies the body, the same way the σ fold does. */
  @Test
  void underW36TheUtxoFoldAppliesTheBody() {
    byte[] tx = guarded(address(), true, false);
    byte[] id = Blake2b.hash256(guardedBody(address(), true));

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(block(List.of(tx), List.of()), W36);

    assertEquals(UtxoLookup.TOMBSTONE, diff.get(new UtxoKey(INPUT_B, 0)), diff.toString());
    assertTrue(diff.get(new UtxoKey(id, 0)) instanceof UtxoLookup.Present, diff.toString());
    assertEquals(2, diff.size(), diff.toString());
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static List<String> phase1(
      LeiosPrototype generation, TxLevelProjection levels, ConwayBlockBody body) {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(levels);
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    validator.setLeiosPrototype(generation);
    return validator.divergences(SLOT, body);
  }

  /** The live σ fold of one Dijkstra ranking block carrying {@code tx}. */
  private static LedgerState sigmaFold(TxLevelProjection levels, byte[] tx) {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(INPUT_B, 0), SPENT_ADDRESS, TWO_ADA);
    state.seedUtxo(new Transaction.Input(INPUT_C, 0), SPENT_ADDRESS, TWO_ADA);
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setTxLevelProjection(levels);
    tracker.applyBlock(new LedgerPoint(SLOT, Blake2b.hash256(tx)), rankingBlock(tx));
    return state;
  }

  /**
   * A single-level transaction: spends {@code B} into 1.8 ada at {@code out} plus the fee, pledges
   * {@code C}, is guarded by {@link #WELLFORMED} (a reference script on a reference input when
   * {@code withReference}) and carries its guarding redeemer, and the script as a key-8 witness
   * when {@code key8}.
   */
  private static byte[] guarded(byte[] out, boolean withReference, boolean key8) {
    byte[] body = guardedBody(out, withReference);
    return DijkstraSubTxWire.tx3(body, guardingWitness(body, key8));
  }

  /** Vkey witness, the guarding redeemer, and key 8 when {@code key8}. */
  private static byte[] guardingWitness(byte[] body, boolean key8) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(key8 ? 3 : 2)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .writeUInt(5)
            .writeEncoded(redeemer(6, 0));
    if (key8) {
      w.writeUInt(8).writeTag(258).writeArrayHeader(1).writeBytes(WELLFORMED.cbor());
    }
    return w.toByteArray();
  }

  private static byte[] guardedBody(byte[] out, boolean withReference) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT_B, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(out, OUT)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    fields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(WELLFORMED.scriptHash())
            .toByteArray());
    if (withReference) {
      fields.put(18, DijkstraSubTxWire.inputSet(REF_WELLFORMED, 0));
    }
    return DijkstraSubTxWire.body(fields);
  }

  /** A later Conway-shaped transaction spending {@code txId#0} (the key address) with its key. */
  private static byte[] spend(byte[] txId) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(txId, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_600_000L)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    byte[] body = DijkstraSubTxWire.body(fields);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .toByteArray();
    return DijkstraSubTxWire.tx3(body, witnesses);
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
   * nil, nil]}, decoded as a Dijkstra ranking block body under rc-2026w41 (key 8 reads there only).
   */
  private static ConwayBlockBody block(List<byte[]> transactions, List<Integer> invalid) {
    return ConwayBlockBody.decodeNonSegregated(blockBody(transactions, invalid), 12, W41);
  }

  private static byte[] blockBody(List<byte[]> transactions, List<Integer> invalid) {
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
    return w.writeEncoded(txs.toByteArray()).writeNull().writeNull().toByteArray();
  }

  /**
   * A non-segregated Dijkstra ranking block {@code [8, [header, block_body]]} carrying {@code tx}.
   */
  private static byte[] rankingBlock(byte[] tx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeEncoded(DijkstraSubTxWire.praosHeader(SLOT, DijkstraSubTxWire.ISSUER_VKEY))
        .writeEncoded(blockBody(List.of(tx), List.of()))
        .toByteArray();
  }

  /** A key-locked enterprise address of {@link #SEED}'s key. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /** {@code B} and {@code C} at the key address, and the reference input. */
  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    view.put(new Transaction.Input(INPUT_C, 0), twoAda);
    Credential key = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(
        new Transaction.Input(REF_WELLFORMED, 0),
        new UtxoEntry(TWO_ADA, key, MultiAsset.EMPTY, WELLFORMED));
    return view;
  }
}
