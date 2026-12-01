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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P1-PAR: per-block Conway Phase-2 evaluation runs the jobs recorded during the sequential
 * UTxO-overlay pass in parallel and folds each outcome in exact transaction order. A multi-Plutus-tx
 * block must therefore report byte-identically to sequential evaluation: the same verdicts, the
 * same error ordering, and the same intra-block UTxO chaining (a tx spending an output created
 * earlier in the same block resolves).
 */
final class BlockValidatorParallelPhase2Test {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A script-locked output (header 0x10) — spendable without a vkey witness, to focus on inputs. */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(
        com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return blockTxWith(tx, MempoolTxs.voterSignatures(tx));
  }

  private static ConwayBlockBody.BlockTransaction blockTxWith(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);
  }

  private static ConwayBlockBody.BlockTransaction blockTxInvalid(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, false);
  }

  /**
   * A trivial V3 validator {@code (lam x (con unit ()))} — ignores its arg and ends in unit, as a
   * V3 script must (X54); canonical uplc flat.
   */
  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));
  }

  private static byte[] scriptLockedAddress(WitnessSet.PlutusScript validator) {
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    return scriptAddr;
  }

  private static WitnessSet plutusWs(WitnessSet.PlutusScript validator) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                new byte[0],
                new byte[] {0x00},
                100_000_000,
                100_000_000)));
  }

  /** A redeemer with no witness script and no reference script — bean evaluates it INVALID. */
  private static WitnessSet unfindableWs() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND,
                0,
                new byte[0],
                new byte[] {0x00},
                1000,
                1000)));
  }

  @Test
  void chainedValidPlutusBlockHasNoDivergence() {
    // tx1 (plain) creates a script-locked output; tx2/tx3/tx4 (plutus) form a spend chain in which
    // every link spends an output created EARLIER IN THE SAME BLOCK. Three Plutus jobs clear the
    // parallel threshold (>= 2): an empty divergence list proves the sequential overlay fold still
    // feeds every parallel job the producing transaction's outputs.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = scriptLockedAddress(validator);

    byte[] tx1Id = Blake2b.hash256(new byte[] {0x51});
    Transaction tx1 =
        new Transaction(
            tx1Id,
            List.of(new Transaction.Input(filled(32, 0x0A), 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))),
            0);

    byte[] tx2Id = Blake2b.hash256(new byte[] {0x52});
    Transaction tx2 =
        new Transaction(
            tx2Id,
            List.of(new Transaction.Input(tx1Id, 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(1_000_000))),
            0);

    byte[] tx3Id = Blake2b.hash256(new byte[] {0x53});
    Transaction tx3 =
        new Transaction(
            tx3Id,
            List.of(new Transaction.Input(tx2Id, 0)),
            List.of(new Transaction.Output(scriptAddr, Transaction.Value.ada(900_000))),
            0);

    byte[] tx4Id = Blake2b.hash256(new byte[] {0x54});
    Transaction tx4 =
        new Transaction(
            tx4Id, List.of(new Transaction.Input(tx3Id, 0)), List.of(out(800_000)), 0);

    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(new Transaction.Input(filled(32, 0x0A), 0), UtxoEntry.ofCoin(2_000_000));

    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(
                blockTx(tx1),
                blockTxWith(tx2, plutusWs(validator)),
                blockTxWith(tx3, plutusWs(validator)),
                blockTxWith(tx4, plutusWs(validator))));

    BlockValidator v = new BlockValidator(new HashMap<>(live), null, -1);
    List<String> divergences = v.phase2Divergences(body);
    assertEquals(
        List.of(),
        divergences,
        "a chained all-valid Plutus block must resolve intra-block spends: " + divergences);
  }

  @Test
  void mixedValidAndInvalidPreservesExactOrderAndSemantics() {
    // tx1 valid + passing (no message); tx2 is_valid=false + passing (VALID-but-flagged);
    // tx3 valid + unfindable script (INVALID-but-flagged); tx4 is_valid=false + unfindable
    // (bean INVALID agrees with the flag: no message, and its collateral is consumed, not its
    // inputs). Four Phase-2 jobs clear the parallel threshold; the two divergences must come out
    // in exact transaction order with byte-identical messages.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = scriptLockedAddress(validator);
    Transaction.Output scriptOut =
        new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000));

    // Every spending tx gets its own funding input: a valid tx removes its spent input from the
    // working overlay, so sharing one input would leave the later txs unresolvable (NOT JUDGED).
    Transaction.Input fundS1 = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input fundS2 = new Transaction.Input(filled(32, 0x0B), 1);
    Transaction.Input fundS4 = new Transaction.Input(filled(32, 0x0B), 2);
    Transaction.Input fundPlain = new Transaction.Input(filled(32, 0x0C), 0);
    Transaction.Input collA = new Transaction.Input(filled(32, 0x0D), 0);
    Transaction.Input collB = new Transaction.Input(filled(32, 0x0E), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    // The SPEND redeemers of tx1/tx2/tx4 resolve against script-locked funding outputs.
    live.put(fundS1, LedgerValidator.entryOf(scriptOut));
    live.put(fundS2, LedgerValidator.entryOf(scriptOut));
    live.put(fundS4, LedgerValidator.entryOf(scriptOut));
    live.put(fundPlain, UtxoEntry.ofCoin(1_000));
    live.put(collA, UtxoEntry.ofCoin(5_000_000));
    live.put(collB, UtxoEntry.ofCoin(5_000_000));

    byte[] tx1Id = Blake2b.hash256(new byte[] {0x61});
    Transaction tx1 = new Transaction(tx1Id, List.of(fundS1), List.of(out(900)), 100);

    byte[] tx2Id = Blake2b.hash256(new byte[] {0x62});
    Transaction tx2 =
        new Transaction(
            tx2Id,
            List.of(fundS2),
            List.of(out(900)),
            100,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collA), out(500_000), 0));

    byte[] tx3Id = Blake2b.hash256(new byte[] {0x63});
    Transaction tx3 = new Transaction(tx3Id, List.of(fundPlain), List.of(out(900)), 100);

    byte[] tx4Id = Blake2b.hash256(new byte[] {0x64});
    Transaction tx4 =
        new Transaction(
            tx4Id,
            List.of(fundS4),
            List.of(out(900)),
            100,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collB), out(500_000), 0));
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(
                blockTxWith(tx1, plutusWs(validator)),
                blockTxInvalid(tx2, plutusWs(validator)),
                blockTxWith(tx3, unfindableWs()),
                blockTxInvalid(tx4, unfindableWs())));

    BlockValidator v = new BlockValidator(new HashMap<>(live), null, -1);
    List<String> divergences = v.phase2Divergences(body);
    assertEquals(2, divergences.size(), "only the two flag disagreements diverge: " + divergences);
    assertEquals(
        HEX.formatHex(tx2Id) + ": bean phase-2 VALID but is_valid=false",
        divergences.get(0),
        "the is_valid=false collateral-consuming tx reports first, byte-identically");
    assertTrue(
        divergences.get(1).startsWith(HEX.formatHex(tx3Id) + ": bean phase-2 INVALID but is_valid=true"),
        "the unfindable-script tx reports second, in transaction order: " + divergences.get(1));
  }

  @Test
  void repeatedEvaluationIsDeterministic() {
    // Parallel evaluation must not leak cross-thread nondeterminism into verdicts or ordering:
    // ten runs of a 4-job block agree exactly.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    byte[] scriptAddr = scriptLockedAddress(validator);
    Transaction.Output scriptOut =
        new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000));

    List<Transaction.Input> funds = new ArrayList<>();
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    for (int i = 0; i < 4; i++) {
      Transaction.Input fund = new Transaction.Input(filled(32, 0x20 + i), 0);
      funds.add(fund);
      live.put(fund, LedgerValidator.entryOf(scriptOut));
    }
    List<ConwayBlockBody.BlockTransaction> txs = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      byte[] txId = Blake2b.hash256(new byte[] {(byte) (0x70 + i)});
      Transaction tx = new Transaction(txId, List.of(funds.get(i)), List.of(out(900)), 100);
      txs.add((i % 2 == 0) ? blockTxWith(tx, plutusWs(validator)) : blockTxInvalid(tx, plutusWs(validator)));
    }
    ConwayBlockBody body = new ConwayBlockBody(List.copyOf(txs));

    BlockValidator v = new BlockValidator(new HashMap<>(live), null, -1);
    List<String> first = v.phase2Divergences(body);
    assertEquals(2, first.size(), "the two is_valid=false txs disagree: " + first);
    for (int run = 0; run < 10; run++) {
      assertEquals(first, v.phase2Divergences(body), "run " + run + " must agree exactly");
    }
  }
}
