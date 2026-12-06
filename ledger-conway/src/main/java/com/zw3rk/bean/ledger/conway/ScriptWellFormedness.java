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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Babbage+ UTXOW script well-formedness (NDC-2): {@code validateScriptsWellFormed} (cardano-ledger
 * {@code a8202cd7f3} {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:249-290},
 * run at {@code :394}; tag {@code cardano-ledger-conway-1.22.1.0} {@code :253-277}, {@code :378}).
 * UTXOW sits above UTXOS, where the {@code is_valid} split lives, so the rule binds on both arms.
 * It judges two sets and raises two failures, both of which can fire ({@code sequenceA_}):
 *
 * <ul>
 *   <li>{@code MalformedScriptWitnesses} (Conway UTXOW Sum 16): every script of the witness set
 *       that is not valid;
 *   <li>{@code MalformedReferenceScripts} (Sum 17): every {@code referenceScript} of the outputs
 *       and of the collateral-return output that is not valid. Reference <em>inputs</em> are not
 *       judged: their scripts are already in the UTxO.
 * </ul>
 *
 * <p><b>"Valid".</b> A Plutus script is valid iff the ledger can {@code deserialiseScript} it at
 * its current protocol version (plutus {@code 48e9bf08f4} {@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/SerialisedScript.hs:244-275}, identical at master
 * {@code c3077e3665}): one CBOR byte string whose content flat-decodes with the builtins,
 * constant-type and constr bounds that language and version enable, and (V3 and V4 only) no
 * remainder after the byte string. A native script is valid by construction once decoded, and a
 * native script that does not decode already fails the transaction decode, so only Plutus scripts
 * are judged here.
 *
 * <p><b>The phase boundary.</b> The Plutus Core <em>language version</em> a program declares is
 * <em>not</em> part of well-formedness: upstream checks it in {@code mkTermToEvaluate} ({@code
 * PlutusLedgerApi/Common/Eval.hs:113-122}; Note {@code :311-316}: "makes it a phase 2 failure").
 * Nor is the scope check ({@code checkScope}, {@code :123-125}). {@link UplcFlatDecoder} reports
 * both cases with a {@link UplcFlatDecoder.Phase2DecodeFailure} ({@link
 * UplcFlatDecoder.PlcVersionUnavailableException}: a declared version outside {@code
 * plcVersionsAvailableIn}, whatever the width of its components; {@link
 * UplcFlatDecoder.FreeVariableException}: a de Bruijn index {@code Word64} wider than bean's AST)
 * only after the rest of the program decoded, so such a script is well-formed here, and a script
 * that is also undecodable is malformed. Calling the first "malformed" would turn a canonical
 * {@code is_valid=false} block into a phase-1 rejection, and would refuse at admission a
 * transaction upstream admits.
 *
 * <p>Judged (the ledger-language <em>introduction</em> gate, {@code
 * LedgerLanguageNotAvailableError}, {@code SerialisedScript.hs:256-259}): a PlutusV3 script is
 * malformed at {@code 0 < protocolMajor < 9} (Chang introduces V3), even when its program would
 * otherwise decode — the failure is phase 1, not the phase-2 version case. The transaction decoders
 * already refuse a V3 {@code script_ref} at a Babbage decoder version, so on a live
 * Babbage-or-later chain this arm trips only for witness-set scripts.
 *
 * <p>State-free: every method is a function of its arguments.
 */
public final class ScriptWellFormedness {

  private ScriptWellFormedness() {}

  /**
   * History-scan entry (NDC-2 count-first evidence): the description of the scripts of {@code tx}
   * that upstream's {@code validateScriptsWellFormed} would refuse at {@code protocolMajor}, or
   * empty when none is malformed. On a chain every Babbage-or-later transaction passed this test on
   * both {@code is_valid} arms, so a scan over settled history must find none; a hit is a bean-only
   * bound (a divergence) or a wrong {@code protocolMajor}. Reads the plutus release the process's
   * generation runs, as phase 2 does.
   *
   * @param protocolMajor the major protocol version in force at the transaction's block
   */
  public static java.util.Optional<String> describeMalformed(
      Transaction tx, WitnessSet ws, int protocolMajor) {
    return describeMalformed(tx, ws, protocolMajor, LeiosPrototype.active());
  }

  /**
   * {@link #describeMalformed(Transaction, WitnessSet, int)} under an explicit generation: the
   * plutus release the judged chain's node runs ({@link Phase2Validator#plutusRules}), which for a
   * Dijkstra-era (magic-164) block is not the process default.
   */
  public static java.util.Optional<String> describeMalformed(
      Transaction tx, WitnessSet ws, int protocolMajor, LeiosPrototype generation) {
    Verdict verdict = judge(tx, ws, protocolMajor, generation);
    if (!verdict.malformed()) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        "MalformedScriptWitnesses "
            + hexes(verdict.malformedWitnesses())
            + ", MalformedReferenceScripts "
            + hexes(verdict.malformedReferenceScripts())
            + " at protocol major "
            + protocolMajor);
  }

  /** First protocol major of Babbage, where the rule starts (Alonzo's UTXOW has no such rule). */
  static final int FIRST_PROTOCOL_MAJOR = 7;

  /**
   * The outcome of judging one transaction.
   *
   * @param malformedWitnesses hashes of the malformed witness-set scripts, bytewise ascending
   * @param malformedReferenceScripts hashes of the malformed output / collateral-return reference
   *     scripts, bytewise ascending
   * @param judged how many distinct Plutus scripts were decoded; 0 when the rule had nothing to
   *     compare (the monitored-rule counter only advances for a real judgement)
   */
  record Verdict(
      List<byte[]> malformedWitnesses, List<byte[]> malformedReferenceScripts, int judged) {
    Verdict {
      malformedWitnesses = List.copyOf(malformedWitnesses);
      malformedReferenceScripts = List.copyOf(malformedReferenceScripts);
    }

    boolean malformed() {
      return !malformedWitnesses.isEmpty() || !malformedReferenceScripts.isEmpty();
    }
  }

  private static final Verdict NOTHING = new Verdict(List.of(), List.of(), 0);

  /**
   * Judge the witness-set scripts and the output / collateral-return reference scripts of {@code
   * tx}.
   *
   * @param protocolMajor the ledger's current protocol major (not anything in the transaction)
   * @param generation the Leios prototype generation that selects the plutus release, as phase 2
   *     does ({@link Phase2Validator#plutusRules})
   */
  static Verdict judge(
      Transaction tx, WitnessSet ws, int protocolMajor, LeiosPrototype generation) {
    return judge(tx, ws, List.of(), protocolMajor, generation);
  }

  /**
   * {@link #judge(Transaction, WitnessSet, int, LeiosPrototype)} with the PlutusV4 witness scripts
   * of witness-set key 8 ({@code extraWitnessScripts}), which {@link WitnessSet} does not carry
   * (rc-2026w41; none before). Upstream's {@code scriptTxWitsL} holds every witness script of every
   * language, and the ledger runs V4 through V3's entry points, so a V4 script is judged as V3
   * ({@link Phase2Validator#decodeLanguage}).
   */
  static Verdict judge(
      Transaction tx,
      WitnessSet ws,
      List<WitnessSet.PlutusScript> extraWitnessScripts,
      int protocolMajor,
      LeiosPrototype generation) {
    if (protocolMajor < FIRST_PROTOCOL_MAJOR) {
      return NOTHING;
    }
    Map<String, WitnessSet.PlutusScript> witnessScripts = new LinkedHashMap<>();
    if (ws != null) {
      for (List<WitnessSet.PlutusScript> scripts :
          List.of(ws.plutusV1Scripts(), ws.plutusV2Scripts(), ws.plutusV3Scripts())) {
        for (WitnessSet.PlutusScript script : scripts) {
          witnessScripts.putIfAbsent(hex(script.scriptHash()), script);
        }
      }
    }
    for (WitnessSet.PlutusScript script : extraWitnessScripts) {
      witnessScripts.putIfAbsent(hex(script.scriptHash()), script);
    }
    Map<String, WitnessSet.PlutusScript> referenceScripts = new LinkedHashMap<>();
    for (Transaction.Output output : tx.outputs()) {
      addReference(referenceScripts, output);
    }
    if (tx.collateral() != null) {
      addReference(referenceScripts, tx.collateral().returnOutput());
    }
    if (witnessScripts.isEmpty() && referenceScripts.isEmpty()) {
      return NOTHING;
    }
    PlutusRules rules = Phase2Validator.plutusRules(generation);
    int plutusMajor = rules.protocolVersion(protocolMajor);
    // A script in both sets is decoded once; the verdict is a function of the script alone.
    Map<String, Boolean> verdicts = new HashMap<>();
    List<byte[]> badWitnesses =
        collectMalformed(witnessScripts, verdicts, rules, plutusMajor, protocolMajor);
    List<byte[]> badReferences =
        collectMalformed(referenceScripts, verdicts, rules, plutusMajor, protocolMajor);
    return new Verdict(badWitnesses, badReferences, verdicts.size());
  }

  /**
   * Raise the structured UTXOW failure when {@link #judge} finds a malformed script: {@link
   * ConwayApplyTxErr.MalformedScripts} (Sum 16) when the witness set holds one, else {@link
   * ConwayApplyTxErr.MalformedReferenceScripts} (Sum 17). The message names both sets.
   *
   * @return the verdict, so a caller can count a judgement ({@link Verdict#judged()})
   * @throws ValidationException when a script is malformed
   */
  static Verdict require(
      Transaction tx, WitnessSet ws, int protocolMajor, LeiosPrototype generation) {
    Verdict verdict = judge(tx, ws, protocolMajor, generation);
    raiseIfMalformed(tx, verdict);
    return verdict;
  }

  /**
   * Throws the structured failure of {@link #require} when {@code verdict} holds a malformed
   * script.
   */
  static void raiseIfMalformed(Transaction tx, Verdict verdict) {
    if (!verdict.malformed()) {
      return;
    }
    String message =
        "malformed scripts (MalformedScriptWitnesses "
            + hexes(verdict.malformedWitnesses())
            + ", MalformedReferenceScripts "
            + hexes(verdict.malformedReferenceScripts())
            + ") in tx "
            + LedgerValidator.id(tx);
    // CN99: Babbage/Rules/Utxow.hs:280 (sequenceA_) reports MalformedScriptWitnesses (Sum 16) and
    // MalformedReferenceScripts (Sum 17), in that order, when both sets hold a malformed script:
    // the witness failure stays the primary and the reference failure rides beside it.
    if (verdict.malformedWitnesses().isEmpty()) {
      throw new ValidationException(
          message,
          new ConwayApplyTxErr.MalformedReferenceScripts(verdict.malformedReferenceScripts()));
    }
    ValidationException witnessFailure =
        new ValidationException(
            message, new ConwayApplyTxErr.MalformedScripts(verdict.malformedWitnesses()));
    throw verdict.malformedReferenceScripts().isEmpty()
        ? witnessFailure
        : witnessFailure.withAdditionalStructuredErrors(
            List.of(
                new ConwayApplyTxErr.MalformedReferenceScripts(
                    verdict.malformedReferenceScripts())));
  }

  /**
   * Whether the ledger can deserialise {@code script} at {@code plutusMajor} under {@code
   * protocolMajor}: upstream's {@code deserialiseScript}. A grammar or flat-decoding failure
   * ({@link CborException}, {@link IllegalArgumentException}) is malformed; the phase-2 version
   * case ({@link UplcFlatDecoder.Phase2DecodeFailure}) decodes whole and is well-formed here. An
   * operational failure — {@link IllegalStateException} from an interrupted {@code DeepStack}
   * decode, {@link java.util.concurrent.RejectedExecutionException}, a {@link VirtualMachineError}
   * — is <b>not</b> a ledger verdict and propagates instead of manufacturing a deterministic {@code
   * MalformedScriptWitnesses} refusal. A PlutusV3 script is malformed before Chang: {@code
   * ledgerLanguageIntroducedIn} is 9 for V3 ({@code SerialisedScript.hs:256-259}), so at {@code 0 <
   * protocolMajor < 9} upstream raises {@code LedgerLanguageNotAvailableError}, not a phase-2
   * failure.
   */
  static boolean isWellFormed(
      WitnessSet.PlutusScript script, PlutusRules rules, int plutusMajor, int protocolMajor) {
    if (protocolMajor > 0
        && protocolMajor < 9
        && script.language() == WitnessSet.PlutusScript.Language.V3) {
      return false;
    }
    try {
      UplcFlatDecoder.decode(
          Phase2Validator.scriptFlat(script.cborReadOnly(), script.language()),
          Phase2Validator.decodeLanguage(script.language()),
          plutusMajor,
          rules);
      return true;
    } catch (UplcFlatDecoder.Phase2DecodeFailure phase2Case) {
      return true; // decodes whole; the declared PLC version is a phase-2 failure upstream
    } catch (CborException | IllegalArgumentException malformed) {
      return false;
    }
  }

  private static void addReference(
      Map<String, WitnessSet.PlutusScript> into, Transaction.Output output) {
    // referenceScript() is null for a native reference script: never judged.
    if (output != null && output.referenceScript() != null) {
      into.putIfAbsent(hex(output.referenceScript().scriptHash()), output.referenceScript());
    }
  }

  private static List<byte[]> collectMalformed(
      Map<String, WitnessSet.PlutusScript> scripts,
      Map<String, Boolean> verdicts,
      PlutusRules rules,
      int plutusMajor,
      int protocolMajor) {
    List<byte[]> bad = new ArrayList<>();
    for (Map.Entry<String, WitnessSet.PlutusScript> entry : scripts.entrySet()) {
      boolean ok =
          verdicts.computeIfAbsent(
              entry.getKey(),
              ignored -> isWellFormed(entry.getValue(), rules, plutusMajor, protocolMajor));
      if (!ok) {
        bad.add(entry.getValue().scriptHash());
      }
    }
    // Haskell `Set ScriptHash` order: unsigned lexicographic.
    bad.sort(Arrays::compareUnsigned);
    return bad;
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private static String hexes(List<byte[]> hashes) {
    return hashes.stream().map(ScriptWellFormedness::hex).toList().toString();
  }
}
