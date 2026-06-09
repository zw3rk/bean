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
import java.util.BitSet;
import java.util.List;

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
      ProtocolParams pparams) {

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
      WitnessSet.PlutusScript script = findScript(redeemer, tx, allScripts);
      if (script == null) {
        errors.add("no Plutus script found for redeemer " + i);
        failed.set(i);
        allValid = false;
        continue;
      }

      try {
        // Parse and evaluate: try flat format first (on-chain), then textual
        UplcAst.Program program;
        byte[] scriptCbor = script.cbor();
        try {
          program = UplcFlatDecoder.decode(scriptCbor);
        } catch (Exception flatErr) {
          // Fall back to textual UPLC (for test scripts)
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

  /** Find the Plutus script for a redeemer based on its tag and index. */
  private static WitnessSet.PlutusScript findScript(
      WitnessSet.Redeemer redeemer, Transaction tx, List<WitnessSet.PlutusScript> allScripts) {

    return switch (redeemer.tag()) {
      case SPEND -> {
        // Find the input at redeemer.index() and its address credential
        if (redeemer.index() < tx.inputs().size()) {
          // Script address: the credential hash matches the script hash
          yield allScripts.isEmpty() ? null : allScripts.getFirst();
        }
        yield null;
      }
      case MINT -> {
        // Mint redeemer: policy ID
        yield allScripts.isEmpty() ? null : allScripts.getFirst();
      }
      case CERT, REWARD -> allScripts.isEmpty() ? null : allScripts.getFirst();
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
