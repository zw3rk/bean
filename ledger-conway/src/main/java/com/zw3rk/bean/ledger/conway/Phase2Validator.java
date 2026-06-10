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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

/**
 * Bridge between the ledger and the UPLC evaluator for phase-2 script validation.
 *
 * <p>Evaluates Plutus scripts (V1/V2/V3) from the transaction's witness set
 * against their redeemers. Each redeemer identifies which script to run
 * (by input index for spending, by policy ID index for minting, etc.).
 *
 * <p>Scripts that fail evaluation are marked in the result's failedRedeemers
 * bit set. The overall validity is true only if all redeemers pass.
 */
public final class Phase2Validator {

  private Phase2Validator() {}

  /**
   * Evaluate all Plutus scripts required by a transaction.
   *
   * @return the result: whether all scripts passed, errors, budget used, failed indices
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo) {

    // Collect all Plutus scripts
    List<WitnessSet.PlutusScript> allScripts = new ArrayList<>();
    allScripts.addAll(witnessSet.plutusV1Scripts());
    allScripts.addAll(witnessSet.plutusV2Scripts());
    allScripts.addAll(witnessSet.plutusV3Scripts());

    // No Plutus scripts → deferred-authorized (always passes)
    if (allScripts.isEmpty()) {
      return new Result(true, List.of(), ExBudget.ZERO, new BitSet());
    }

    List<WitnessSet.Redeemer> redeemers = witnessSet.redeemers();
    if (redeemers.isEmpty()) {
      return new Result(true, List.of(), ExBudget.ZERO, new BitSet());
    }

    // Evaluate each redeemer
    List<String> errors = new ArrayList<>();
    BitSet failed = new BitSet();
    long totalCpu = 0;
    long totalMem = 0;
    boolean allValid = true;

    for (int i = 0; i < redeemers.size(); i++) {
      WitnessSet.Redeemer redeemer = redeemers.get(i);

      // Find the script for this redeemer
      WitnessSet.PlutusScript script = findScript(redeemer, tx, allScripts, utxo);
      if (script == null) {
        errors.add("no Plutus script found for redeemer " + i);
        failed.set(i);
        allValid = false;
        continue;
      }

      try {
        // Parse and evaluate: detect format before parsing.
        // Flat-encoded UPLC has small version naturals as first bytes (≤ 8 for typical
        // versions), while textual UPLC starts with '(' (0x28) or higher bytes.
        UplcAst.Program program;
        byte[] scriptCbor = script.cbor();
        boolean looksFlat = scriptCbor.length >= 3
            && (scriptCbor[0] & 0xFF) <= 8
            && (scriptCbor[1] & 0xFF) <= 8
            && (scriptCbor[2] & 0xFF) <= 8;
        if (looksFlat) {
          program = UplcFlatDecoder.decode(scriptCbor);
        } else {
          program = UplcParser.parse(new String(scriptCbor));
          program = UplcParser.toDeBruijn(program);
        }

        // Build the ScriptContext for this redeemer's purpose
        byte[] contextCbor = buildContext(redeemer, tx);
        UplcAst.Const.DataValue contextData = new UplcAst.Const.DataValue(contextCbor);

        // Apply the script to datum, redeemer, and context
        UplcAst.Term applied =
            new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Apply(
                        program.term(),
                        new UplcAst.Term.Constant(
                            new UplcAst.Const.DataValue(redeemer.datum()))),
                    new UplcAst.Term.Constant(
                        new UplcAst.Const.DataValue(redeemer.redeemerCbor()))),
                new UplcAst.Term.Constant(contextData));

        CekMachine.EvalResult result = CekMachine.evaluateWithBudget(applied);

        // Check the result: scripts must return True
        if (!isTrue(result.value())) {
          errors.add("redeemer " + i + ": script returned false");
          failed.set(i);
          allValid = false;
        } else {
          totalCpu += result.budget().cpu();
          totalMem += result.budget().memory();
        }
      } catch (Exception e) {
        errors.add("redeemer " + i + ": " + e.getMessage());
        failed.set(i);
        allValid = false;
      }
    }

    return new Result(allValid, errors, new ExBudget(totalCpu, totalMem), failed);
  }

  /** Find the Plutus script for a redeemer based on its tag and index,
   *  matching by credential hash (Blake2b-224(languageTag || scriptCbor)). */
  private static WitnessSet.PlutusScript findScript(
      WitnessSet.Redeemer redeemer, Transaction tx,
      List<WitnessSet.PlutusScript> allScripts,
      Map<Transaction.Input, UtxoEntry> utxo) {

    return switch (redeemer.tag()) {
      case SPEND -> {
        // Find the input at redeemer.index() and extract its payment credential
        if (redeemer.index() < tx.inputs().size() && utxo != null) {
          Transaction.Input input = tx.inputs().get(redeemer.index());
          UtxoEntry entry = utxo.get(input);
          if (entry != null && entry.paymentCredential() != null) {
            byte[] targetHash = entry.paymentCredential().hash();
            for (WitnessSet.PlutusScript s : allScripts) {
              if (Arrays.equals(s.scriptHash(), targetHash)) {
                yield s;
              }
            }
          }
        }
        yield null;
      }
      case MINT -> {
        // Mint redeemer: match by policy ID in the mint bundle
        for (WitnessSet.PlutusScript s : allScripts) {
          for (AssetId aid : tx.mint().quantities().keySet()) {
            if (Arrays.equals(s.scriptHash(), aid.policyId())) {
              yield s;
            }
          }
        }
        yield null;
      }
      case CERT, REWARD -> {
        // For cert/reward, match by first script (common case: single script)
        yield allScripts.isEmpty() ? null : allScripts.getFirst();
      }
    };
  }

  /** Build the ScriptContext for a redeemer's purpose. */
  private static byte[] buildContext(WitnessSet.Redeemer redeemer, Transaction tx) {
    return switch (redeemer.tag()) {
      case SPEND -> {
        Transaction.Input spentInput = tx.inputs().isEmpty()
            ? new Transaction.Input(new byte[32], 0)
            : tx.inputs().get(Math.min(redeemer.index(), tx.inputs().size() - 1));
        yield ScriptDataBuilder.buildSpendingContext(spentInput, tx);
      }
      default -> ScriptDataBuilder.buildEmptyContext();
    };
  }

  /** Check if a CEK value represents Plutus True. */
  private static boolean isTrue(CekMachine.CekValue v) {
    return v instanceof CekMachine.CekValue.Con(var c)
        && c instanceof UplcAst.Const.BoolValue(var b)
        && b;
  }

  /** The result of phase-2 script evaluation. */
  public record Result(
      boolean valid,
      List<String> errors,
      ExBudget budgetUsed,
      BitSet failedRedeemers
  ) {}
}
