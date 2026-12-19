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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CekValueComparator;
import com.zw3rk.bean.plutus.uplc.CompiledCek;
import com.zw3rk.bean.plutus.uplc.CompiledProgram;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.DeepStack;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.PlutusProgramCache;
import com.zw3rk.bean.plutus.uplc.PlutusRules;
import com.zw3rk.bean.plutus.uplc.PrefixTemplate;
import com.zw3rk.bean.plutus.uplc.ProgramKey;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridge between the ledger and the UPLC evaluator for phase-2 script validation.
 *
 * <p>Evaluates Plutus scripts (V1/V2/V3) from the transaction's witness set against their
 * redeemers. Each redeemer identifies which script to run (by input index for spending, by policy
 * ID index for minting, etc.).
 *
 * <p>Scripts that fail evaluation are marked in the result's failedRedeemers bit set. The overall
 * validity is true only if all redeemers pass.
 */
public final class Phase2Validator {

  private Phase2Validator() {}

  /**
   * The protocol-major version assumed when a caller does not supply one — the current deployed
   * Conway tip (vanRossem, PV11). It selects the PlutusV1/V2 cost-model semantics variant (A/B/D —
   * see {@link CostModelFromFlat.CostModelTemplate}); V3 is variant-E at every protocol version, so
   * this only matters for V1/V2 scripts (legacy integer-division shape) when replaying pre-PV11
   * history, where the from-genesis driver passes the per-block protocol version explicitly.
   */
  public static final int DEFAULT_PROTOCOL_MAJOR = CostModelFromFlat.VAN_ROSSEM_PV;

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
    return evaluateScripts(tx, witnessSet, pparams, utxo, null);
  }

  /**
   * As above, with a {@link SlotTime} for the ScriptContext validity-interval slot→POSIX conversion
   * ({@code null} emits raw slots — legacy; pass the network's {@code SlotTime} for
   * byte-exactness).
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    return evaluateScripts(tx, witnessSet, pparams, utxo, slotTime, DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * As above, with the {@code protocolMajor} version that selects the PlutusV1/V2 cost-model
   * semantics variant (the consensus-correct path for replaying multi-era history — G4). For the
   * live Conway tip this is the current deployed protocol version; the from-genesis phase-2 driver
   * passes each block's protocol version so a V1 (Alonzo, variant A) or V2 (Babbage→Conway, variant
   * A→B→D) script is costed under exactly the shape its protocol version dictated.
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor) {
    ScriptPurposePlan.Plan plan =
        ScriptPurposePlan.enforce(
            tx, witnessSet, utxo, ScriptPurposePlan.enforcementConfigured(), protocolMajor);
    return evaluateScripts(tx, witnessSet, pparams, utxo, slotTime, protocolMajor, plan);
  }

  /**
   * Evaluate from an already-validated authoritative purpose plan when enforcement is enabled. A
   * null plan preserves the legacy monitor path while the owner gate remains off.
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      ScriptPurposePlan.Plan plan) {
    return evaluateScripts(
        tx,
        witnessSet,
        pparams,
        utxo,
        slotTime,
        protocolMajor,
        protocolMajor,
        plan,
        configuredTextMeasure());
  }

  /**
   * As above, with the judging era's major beside the enacted protocol major. The enacted major
   * selects the Plutus cost-model variant and the version-gated context rules (bootstrap phase,
   * Conway tag 15); the era major selects the era-indexed context rules (the V1/V2 validity
   * closure, the V1/V2 reference-input translation). Live paths pass the birth-era floor above the
   * enacted major; every other overload passes {@code protocolMajor} for both, preserving the
   * legacy single-major behavior.
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      int eraMajor,
      ScriptPurposePlan.Plan plan) {
    return evaluateScripts(
        tx,
        witnessSet,
        pparams,
        utxo,
        slotTime,
        protocolMajor,
        eraMajor,
        plan,
        configuredTextMeasure());
  }

  /**
   * The {@code Text} measure mode the block path and the replay tools use when the caller does not
   * choose: {@link CostModel.TextMeasureMode#ENFORCE} when {@link MonitoredRule#PLUTUS_TEXT_MEMORY}
   * is enforced (its system property), else {@link CostModel.TextMeasureMode#COUNT} (legacy
   * charges, divergences counted in {@link Result#textMeasureDisagreements()}).
   */
  static CostModel.TextMeasureMode configuredTextMeasure() {
    return MonitoredRule.PLUTUS_TEXT_MEMORY.isEnforced()
        ? CostModel.TextMeasureMode.ENFORCE
        : CostModel.TextMeasureMode.COUNT;
  }

  /**
   * As above, with the {@code Text} measure {@code textMeasure} chosen by the caller (NDC-1): a
   * {@code Text} argument of {@code appendString}/{@code equalsString}/{@code encodeUtf8} is sized
   * by characters under the pre-vanRossem semantics variants A-C ({@link
   * CostModelFromFlat.CostModelTemplate#textCostedByByteLength}). {@link
   * CostModel.TextMeasureMode#ENFORCE} charges that; {@link CostModel.TextMeasureMode#COUNT}
   * charges the legacy bytes {@code quot} 4 and counts, in {@link
   * Result#textMeasureDisagreements()}, each successful redeemer the character measure would have
   * failed. Admission (the mempool) passes {@code ENFORCE}; the block path passes its rule's mode.
   * At protocol major 11 and above (variants D-G) the two modes are identical.
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      ScriptPurposePlan.Plan plan,
      CostModel.TextMeasureMode textMeasure) {
    return evaluateScripts(
        tx, witnessSet, pparams, utxo, slotTime, protocolMajor, protocolMajor, plan, textMeasure);
  }

  /**
   * As above, with the judging era's major beside the enacted protocol major (see the {@code int
   * eraMajor} overload above for which rules read which). Live paths pass the birth-era floor above
   * the enacted major.
   */
  public static Result evaluateScripts(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      int eraMajor,
      ScriptPurposePlan.Plan plan,
      CostModel.TextMeasureMode textMeasure) {

    // Collect the witness-set Plutus scripts. (A redeemer's validator may instead be a *reference*
    // script resolved from the UTxO, so allScripts being empty does NOT mean "no phase-2".)
    List<WitnessSet.PlutusScript> allScripts = new ArrayList<>();
    allScripts.addAll(witnessSet.plutusV1Scripts());
    allScripts.addAll(witnessSet.plutusV2Scripts());
    allScripts.addAll(witnessSet.plutusV3Scripts());

    // No redeemers → no phase-2 scripts to run (deferred-authorized).
    List<ScriptPurposePlan.Purpose> plutusPurposes = plan == null ? null : plan.plutusPurposes();
    List<WitnessSet.Redeemer> redeemers =
        plan == null
            ? witnessSet.redeemers()
            : plutusPurposes.stream().map(ScriptPurposePlan.Purpose::redeemer).toList();
    if (redeemers.isEmpty()) {
      return new Result(true, List.of(), ExBudget.ZERO, new BitSet());
    }
    if (plan != null) {
      requireCostModels(plutusPurposes, pparams);
      requireCollectableLegacyContexts(tx, plutusPurposes, slotTime);
    }

    // One DeepStack entry per transaction: the whole redeemer loop runs on a DeepStack thread,
    // so every UPLC flat decode and CEK evaluation hits the inline fast path instead of hopping
    // threads once per redeemer.
    return DeepStack.run(
        "phase2-validate",
        () ->
            evaluateScriptsUnderDeepStack(
                tx,
                witnessSet,
                pparams,
                utxo,
                slotTime,
                protocolMajor,
                eraMajor,
                plan,
                textMeasure,
                allScripts,
                redeemers,
                plutusPurposes));
  }

  /**
   * The per-transaction redeemer evaluation, always executed under {@code DeepStack.run} (see
   * above): transaction context setup plus the redeemer loop, returning the combined result. The
   * script, redeemer and purpose lists arrive computed so the empty-redeemers early return above
   * never enters the deep stack.
   */
  private static Result evaluateScriptsUnderDeepStack(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      int eraMajor,
      ScriptPurposePlan.Plan plan,
      CostModel.TextMeasureMode textMeasure,
      List<WitnessSet.PlutusScript> allScripts,
      List<WitnessSet.Redeemer> redeemers,
      List<ScriptPurposePlan.Purpose> plutusPurposes) {
    // One redeemer-independent TxInfo (+ sorted inputs) build per language per transaction: the
    // context prefix is identical for every redeemer, so share it through a per-transaction cache.
    ScriptContextBuilder.TxContextCache txContexts =
        new ScriptContextBuilder.TxContextCache(
            tx, witnessSet, utxo, slotTime, protocolMajor, eraMajor);
    // Witness and reference scripts indexed by hash once per transaction (instead of rescanning
    // both for every redeemer).
    Map<BytesKey, WitnessSet.PlutusScript> scriptIndex =
        plan == null ? indexScriptsByHash(tx, allScripts, utxo) : null;
    // Decoded UPLC programs shared across redeemers invoking the same script instance.
    Map<WitnessSet.PlutusScript, UplcAst.Program> decodedPrograms = new IdentityHashMap<>();

    // Evaluate each redeemer
    List<String> errors = new ArrayList<>();
    BitSet failed = new BitSet();
    long totalCpu = 0;
    long totalMem = 0;
    int textDisagreements = 0;
    boolean allValid = true;
    // The plutus release the generation runs, and the protocol version it reads its tables at: the
    // decoder, the cost-model template and the machine get that version, the ScriptContext keeps
    // the ledger's own.
    PlutusRules rules = plutusRules(LeiosPrototype.active());
    int plutusMajor = rules.protocolVersion(protocolMajor);

    for (int i = 0; i < redeemers.size(); i++) {
      WitnessSet.Redeemer redeemer = redeemers.get(i);

      // Find the script for this redeemer
      WitnessSet.PlutusScript script =
          plan == null
              ? findScript(redeemer, tx, allScripts, utxo, scriptIndex, txContexts)
              : plutusPurposes.get(i).provider().plutus();
      if (script == null) {
        if (redeemer.tag() != WitnessSet.Redeemer.Tag.GUARD
            && !ScriptContextBuilder.isRedeemerPointerInRange(redeemer, tx, txContexts)) {
          ScriptContextBuilder.ContextError e =
              ScriptContextBuilder.ContextError.redeemerPointerPointsToNothing(
                  redeemer.tag(), redeemer.index());
          if (plan != null) {
            throw new ValidationException(
                "CollectErrors [BadTranslation ("
                    + e.getMessage()
                    + ")] for the Plutus script of "
                    + redeemer.tag()
                    + " "
                    + Integer.toUnsignedLong(redeemer.index()),
                null,
                null,
                e);
          }
          errors.add("redeemer " + i + " (tag=" + redeemer.tag() + "): " + e.getMessage());
          failed.set(i);
          return Result.planInvalid(errors, failed);
        }
        errors.add(
            "no Plutus script found for redeemer "
                + i
                + " (tag="
                + redeemer.tag()
                + ")"
                + diagnoseUnresolved(redeemer, tx, utxo));
        failed.set(i);
        allValid = false;
        continue;
      }

      // HC31: what a failure explanation needs to re-run this redeemer with a trace log.
      UplcAst.Term traceTerm = null;
      CekMachine.MachineParameters traceParams = null;
      java.util.function.Supplier<CostModel> traceCost = null;
      try {
        // P-PEEL: a script's bytes are one CBOR byte string around flat, unwrapped exactly as the
        // pinned deserializer does (scriptFlat); then flat-decode. Redeemers invoking the same
        // script instance share the decoded program.
        UplcAst.Program program = decodedPrograms.get(script);
        boolean scopeChecked = program != null;
        // The cross-transaction tier anchor (L2a/L2b state) for this script, when one is in hand:
        // a per-transaction hit re-resolves it globally, a global hit adopts it, and a fresh
        // decode adopts the install winner below.
        PlutusProgramCache.Decoded tierAnchor =
            program == null
                ? null
                : lookupTierAnchor(script, decodeLanguage(script.language()), plutusMajor, rules);
        // L1 program-cache install coordinates: set only when this redeemer freshly decodes (a
        // global hit either supplies a scope-checked program or a deferred scope failure below).
        ProgramKey cacheKey = null;
        byte[] cacheFlat = null;
        PlutusProgramCache.ScopeFailed cachedScopeFailure = null;
        if (program == null) {
          byte[] flat;
          try {
            flat = scriptFlat(script.cborReadOnly(), script.language());
          } catch (RuntimeException e) {
            throw new ValidationException(
                "ValidationTagMismatch: malformed Plutus script bytes for redeemer ("
                    + redeemer.tag()
                    + ", "
                    + redeemer.index()
                    + "): "
                    + e.getMessage());
          }
          CostModelParamOrder.PlutusLanguage evalLanguage = decodeLanguage(script.language());
          ProgramKey key =
              new ProgramKey(BytesKey.of(script.scriptHash()), evalLanguage, plutusMajor, rules);
          PlutusProgramCache.Entry cached = PlutusProgramCache.lookup(key, flat);
          if (cached instanceof PlutusProgramCache.DecodeFailed decodeFailed) {
            throw new ValidationException(
                "ValidationTagMismatch: malformed Plutus script bytes for redeemer ("
                    + redeemer.tag()
                    + ", "
                    + redeemer.index()
                    + "): "
                    + decodeFailed.message());
          } else if (cached instanceof PlutusProgramCache.Decoded decoded) {
            program = decoded.program();
            scopeChecked = true;
            tierAnchor = decoded;
          } else if (cached instanceof PlutusProgramCache.ScopeFailed scopeFailed) {
            // The program is usable for context building; its scope verdict is reproduced after
            // the NoCostModel check and ScriptContextBuilder.arguments, exactly where the fresh
            // check would throw (ContextError keeps precedence over the scope failure).
            program = scopeFailed.program();
            cachedScopeFailure = scopeFailed;
          } else {
            try {
              program = UplcFlatDecoder.decode(flat, evalLanguage, plutusMajor, rules);
            } catch (RuntimeException e) {
              PlutusProgramCache.install(
                  key, new PlutusProgramCache.DecodeFailed(flat, e.getMessage()));
              throw new ValidationException(
                  "ValidationTagMismatch: malformed Plutus script bytes for redeemer ("
                      + redeemer.tag()
                      + ", "
                      + redeemer.index()
                      + "): "
                      + e.getMessage());
            }
            cacheKey = key;
            cacheFlat = flat;
          }
        }

        // Single ScriptContext build per redeemer: the argument terms are built ONCE here,
        // before the missing-cost-model and scope checks, so a ContextError keeps precedence
        // over both (including on cached scope failures). `applied` is folded lazily from these
        // exact same terms below, and the tiers resume from them directly — buildContext is
        // never called twice, even on cold scope checks, L1 fallback, shadow mode, or failure
        // tracing. Calling convention: V1/V2 spend = 3 args, mint/cert/reward = 2; V3 = 1.
        // See ScriptContextBuilder.
        UplcAst.Term[] scriptArgs =
            ScriptContextBuilder.arguments(
                script.language(),
                redeemer,
                tx,
                witnessSet,
                utxo,
                slotTime,
                protocolMajor,
                txContexts);

        // Evaluate within the redeemer's DECLARED budget (restricting mode): a script that
        // overruns its declared exUnits aborts (BudgetExhausted, caught below → failed), exactly
        // as the node fails such a script. A Plutus validator SUCCEEDS iff it evaluates without
        // error within budget AND its result is one its language accepts (requireValidResult:
        // V3 must end in unit). exUnitsSteps is the CPU dimension, exUnitsMem the memory.
        ExBudget declared = new ExBudget(redeemer.exUnitsSteps(), redeemer.exUnitsMem());
        // Charge against the chain's DEPLOYED per-protocol-version cost model for this script's
        // language. A language the deployed models leave out fails here (NoCostModel, X60); only
        // when bean holds no cost models at all does the default variant-E model stand in. The
        // cost model → execution budget is consensus-critical, so a script must be costed with
        // exactly the model the deployed protocol version dictates (A4).
        if (plan == null && costModelsKnown(pparams) && !hasCostModel(script.language(), pparams)) {
          errors.add(
              "redeemer "
                  + i
                  + " ("
                  + script.language()
                  + " "
                  + redeemer.tag()
                  + "): NoCostModel: no deployed cost model for Plutus"
                  + script.language());
          failed.set(i);
          return Result.planInvalid(errors, failed);
        }
        CostModel cost =
            costModelFor(script.language(), pparams, declared, plutusMajor, textMeasure);
        // Folded lazily from the exact terms built once above — never a second context build:
        // the scope check, the tiers, the shadow baseline and failure tracing all share this
        // one AST.
        UplcAst.Term applied = applyToArguments(program, scriptArgs);
        // Upstream scope check (UPLC.checkScope via mkTermToEvaluate) before CEK evaluation: a
        // dormant free variable must fail phase 2 even when the evaluator would never force it.
        // Inside the try so DeBruijnError lands in catch (Throwable) as an ordinary phase-2
        // failure, not a planInvalid / CollectErrors failure.
        if (!scopeChecked) {
          if (cachedScopeFailure != null) {
            throw new IllegalArgumentException(cachedScopeFailure.message());
          }
          try {
            checkScope(applied, rules, plutusMajor);
          } catch (RuntimeException e) {
            if (cacheKey != null) {
              PlutusProgramCache.install(
                  cacheKey, new PlutusProgramCache.ScopeFailed(cacheFlat, program, e.getMessage()));
            }
            throw e;
          }
          decodedPrograms.put(script, program);
          if (cacheKey != null) {
            // Publish the verdict cross-transaction; on a lost race the winner's identical-bytes
            // program is equivalent to this one's, and `applied` above already runs this one.
            // The install winner (usually this decode) anchors the L2 tiers.
            PlutusProgramCache.Entry installed =
                PlutusProgramCache.install(
                    cacheKey, new PlutusProgramCache.Decoded(cacheFlat, program));
            if (installed instanceof PlutusProgramCache.Decoded decoded) {
              tierAnchor = decoded;
            }
          }
        }
        CekMachine.MachineParameters parameters =
            new CekMachine.MachineParameters(rules, plutusMajor, program.version());
        traceTerm = applied;
        traceParams = parameters;
        traceCost =
            () -> costModelFor(script.language(), pparams, declared, plutusMajor, textMeasure);
        // Tiered evaluation (L2b compiled, L2a prefix, else the plain baseline): throws exactly
        // as the baseline would, so the catch chain below is unchanged.
        // The tiers resume from the same single-built terms `applied` folds above; rebuilding
        // them here would call buildContext a second time (and could refuse where the served
        // evaluation succeeds). No anchor means the plain baseline runs `applied`.
        UplcAst.Term[] tierArgs = tierAnchor == null ? null : scriptArgs;
        TierOutcome outcome =
            evaluateTier(
                tierAnchor,
                program.term(),
                tierArgs,
                applied,
                cost,
                parameters,
                prefixRecordCeiling(pparams),
                () -> costModelFor(script.language(), pparams, declared, plutusMajor, textMeasure));
        CekMachine.EvalResult result = outcome.result();
        cost = outcome.cost();
        requireValidResult(script.language(), result.value());
        // NDC-1: the script passed under the legacy Text measure; count it when the variant's own
        // measure would have exhausted its declared budget (always false under ENFORCE and D-G).
        if (cost.textMeasureWouldChangeVerdict()) {
          textDisagreements++;
        }
        totalCpu += result.budget().cpu();
        totalMem += result.budget().memory();
      } catch (ScriptContextBuilder.ContextError e) {
        if (plan != null) {
          throw new ValidationException(
              "CollectErrors [BadTranslation ("
                  + e.getMessage()
                  + ")] for the Plutus"
                  + script.language()
                  + " script of "
                  + redeemer.tag()
                  + " "
                  + Integer.toUnsignedLong(redeemer.index()),
              null,
              script.language(),
              e);
        }
        errors.add(
            "redeemer "
                + i
                + " ("
                + script.language()
                + " "
                + redeemer.tag()
                + "): "
                + e.getMessage());
        maybeCapture(script, redeemer, tx, witnessSet, utxo, slotTime, eraMajor, e);
        failed.set(i);
        return Result.planInvalid(errors, failed);
      } catch (Throwable e) {
        // Host failures are not deterministic script verdicts. DeepStack preserves Errors;
        // let them abort validation instead of accepting an is_valid=false transaction.
        if (e instanceof Error error) {
          throw error;
        }
        errors.add(
            "redeemer "
                + i
                + " ("
                + script.language()
                + " "
                + redeemer.tag()
                + "): "
                + e.getMessage()
                + traceExplanation(traceTerm, traceParams, traceCost));
        maybeCapture(script, redeemer, tx, witnessSet, utxo, slotTime, eraMajor, e);
        failed.set(i);
        allValid = false;
      }
    }

    return new Result(
        allValid, true, errors, new ExBudget(totalCpu, totalMem), failed, textDisagreements);
  }

  /**
   * Script collection's refusal of a script whose language has no deployed cost model, on the
   * enforcing path: {@code NoCostModel lang} (cardano-ledger {@code a8202cd7f3} {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:159}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :188}), a {@code CollectErrors} failure of the UTXOS
   * rule on both {@code is_valid} arms ({@code Babbage/Rules/Utxos.hs:143, :206}; relays {@code
   * :181-193, :251-267}), so the transaction is refused before any script runs. The languages are
   * reported in plan order, each once. Without a plan (the monitor path) {@link #costModelFor}
   * fails the redeemer instead. Bean holding no cost models at all is not judged ({@link
   * #costModelsKnown}).
   *
   * @throws ValidationException when a planned script's language has no deployed cost model
   */
  private static void requireCostModels(
      List<ScriptPurposePlan.Purpose> plutusPurposes, ProtocolParams pparams) {
    if (!costModelsKnown(pparams)) {
      return;
    }
    List<Integer> missing = new ArrayList<>();
    for (ScriptPurposePlan.Purpose purpose : plutusPurposes) {
      WitnessSet.PlutusScript.Language language = purpose.provider().plutus().language();
      int id = costModelLanguageId(language);
      if (!hasCostModel(language, pparams) && !missing.contains(id)) {
        missing.add(id);
      }
    }
    if (!missing.isEmpty()) {
      throw new ValidationException(
          "CollectErrors [NoCostModel] no deployed cost model for Plutus language(s) " + missing,
          new ConwayApplyTxErr.MissingCostModels(missing));
    }
  }

  /**
   * Whether bean holds the deployed cost models: parameters with a non-empty {@code cost_models}
   * map. Bean holding none ({@code null} parameters, or an empty map) is "bean does not know them",
   * not "the network deploys none", as for the script-integrity check ({@link
   * LedgerValidator#scriptIntegrityMismatch}); judging the second from the first would refuse every
   * Plutus transaction.
   */
  private static boolean costModelsKnown(ProtocolParams pparams) {
    return pparams != null && !pparams.costModels().isEmpty();
  }

  /**
   * Script collection's refusal of a PlutusV1-V3 context when its translation fails before script
   * execution ({@link ScriptContextBuilder#guardConwayFeaturesForPlutusV1V2} for V1/V2, then {@link
   * ScriptContextBuilder#guardValidityIntervalHorizon} for V1-V3), on the enforcing path: the
   * context error is a {@code CollectErrors [BadTranslation …]} failure of the UTXOS rule on both
   * {@code is_valid} arms (cardano-ledger {@code a8202cd7f3} {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143, :206}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :181-193, :251-267}), so the transaction is refused
   * before any script runs and no collateral is taken. Without a plan (the monitor path) the same
   * error reaches the redeemer's catch below and fails that redeemer, as every other context error
   * there does.
   *
   * @throws ValidationException when a planned script's context guard refuses
   */
  private static void requireCollectableLegacyContexts(
      Transaction tx, List<ScriptPurposePlan.Purpose> plutusPurposes, SlotTime slotTime) {
    for (ScriptPurposePlan.Purpose purpose : plutusPurposes) {
      WitnessSet.PlutusScript.Language language = purpose.provider().plutus().language();
      try {
        if (language == WitnessSet.PlutusScript.Language.V1
            || language == WitnessSet.PlutusScript.Language.V2) {
          ScriptContextBuilder.guardConwayFeaturesForPlutusV1V2(tx);
        }
        ScriptContextBuilder.guardValidityIntervalHorizon(tx.validityInterval(), slotTime);
      } catch (ScriptContextBuilder.ContextError e) {
        ConwayApplyTxErr structured =
            e.reason() == ScriptContextBuilder.ContextError.Reason.TIME_TRANSLATION_PAST_HORIZON
                ? new ConwayApplyTxErr.BadTranslation(
                    conwayTimeTranslationPastHorizonCbor(e.detail()))
                : null;
        throw new ValidationException(
            "CollectErrors [BadTranslation ("
                + e.getMessage()
                + ")] for the Plutus"
                + language
                + " script of "
                + purpose.tag()
                + " "
                + purpose.index(),
            structured,
            language,
            e);
      }
    }
  }

  /**
   * Conway {@code ConwayContextError} CBOR for {@code BabbageContextError (AlonzoContextError
   * (TimeTranslationPastHorizon err))}: {@code [8, [7, err]]} ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:249-250} and {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:306-307}).
   */
  private static byte[] conwayTimeTranslationPastHorizonCbor(String detail) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeText(detail)
        .toByteArray();
  }

  /**
   * The result check every successful evaluation passes through: plutus-ledger-api's {@code
   * processLogsAndErrors} (plutus 1.68.0.0 {@code 0768946c}, {@code
   * PlutusLedgerApi/Common/Eval.hs:298-308}; the same lines at 1.56.0.0, at {@code 252301cb} and at
   * 1.71.0.0 {@code :313-323}), called by both {@code evaluateScriptRestricting} and {@code
   * evaluateScriptCounting}:
   *
   * <pre>{@code
   * UPLC.CekSuccessConstant (Some (ValueOf DefaultUniUnit ())) -> pure ()
   * UPLC.CekSuccessConstant {} -> handleOldVersions
   * UPLC.CekSuccessNonConstant {} -> handleOldVersions
   * where
   *   handleOldVersions = unless (ll == PlutusV1 || ll == PlutusV2) $ throwError InvalidReturnValue
   * }</pre>
   *
   * <p>So a PlutusV1 or PlutusV2 script may end in any value, and every other language must end in
   * the unit constant: another constant, or a non-constant (a lambda, a delay, a constructor, a
   * partially applied builtin), fails the script. cardano-ledger evaluates a V3 script through
   * {@code PV3.evaluateScriptRestricting} ({@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:568-571}; {@code :523-526} in
   * cardano-ledger-conway-1.22.1.0's tree), which passes {@code PlutusV3} as the ledger language,
   * and maps the {@code Left} to a failed script ({@code
   * Cardano/Ledger/Plutus/Evaluate.hs:376-380}; {@code :388-392}).
   *
   * @throws InvalidReturnValue when the language requires unit and {@code value} is not unit
   */
  static void requireValidResult(
      WitnessSet.PlutusScript.Language language, CekMachine.CekValue value) {
    if (language == WitnessSet.PlutusScript.Language.V1
        || language == WitnessSet.PlutusScript.Language.V2) {
      return;
    }
    if (value instanceof CekMachine.CekValue.Con con
        && con.value() instanceof UplcAst.Const.UnitValue) {
      return;
    }
    throw new InvalidReturnValue();
  }

  /** plutus {@code dijkstraPV} ({@code PlutusLedgerApi/Common/ProtocolVersions.hs:90-91}). */
  private static final int DIJKSTRA_PV = 12;

  /**
   * Upstream's scope check ({@code UntypedPlutusCore/Check/Scope.hs}), run by {@code
   * mkTermToEvaluate} ({@code PlutusLedgerApi/Common/Eval.hs:127-134} at 1.73.0.0) before the CEK
   * machine runs: every de Bruijn variable must resolve to an enclosing lambda, and every lambda
   * binder must carry index 0. A dormant free variable inside an unevaluated {@code Delay} (or an
   * unused argument) must still fail: the CEK machine would never look it up, so without this check
   * such a script would wrongly succeed.
   *
   * <p>Upstream checks the <em>applied</em> term in one of two modes: {@code NoCaseConstr} below
   * {@code dijkstraPV} (the {@code Constr}/{@code Case} subtrees are not traversed) and {@code
   * Full} from {@code dijkstraPV} on (fields, scrutinee and branches are traversed too). Only the
   * 1.73 rules know {@code Full} (1.68 and 1.71 predate {@code ScopeCheckMode}), so the full walk
   * applies exactly under {@code DIJKSTRA_1_73} at protocol 12 on.
   *
   * <p>Iterative over an explicit work stack so even a 100,000-deep term cannot overflow the call
   * stack.
   *
   * @throws IllegalArgumentException {@code DeBruijnError: FreeIndex i} on the first out-of-scope
   *     variable or non-zero binder
   */
  static void checkScope(UplcAst.Term root, PlutusRules rules, int plutusMajor) {
    boolean full = rules.isDijkstra173() && plutusMajor >= DIJKSTRA_PV;
    record Frame(UplcAst.Term term, int level) {}
    ArrayDeque<Frame> stack = new ArrayDeque<>();
    stack.push(new Frame(root, 0));
    while (!stack.isEmpty()) {
      Frame frame = stack.pop();
      UplcAst.Term term = frame.term();
      int level = frame.level();
      switch (term) {
        case UplcAst.Term.Variable(var name) -> {
          int idx = name.deBruijnIndex();
          if (idx <= 0 || idx > level) {
            throw new IllegalArgumentException("DeBruijnError: FreeIndex " + idx);
          }
        }
        case UplcAst.Term.Lambda(var name, var body) -> {
          if (name.isDeBruijn() && name.deBruijnIndex() != 0) {
            throw new IllegalArgumentException("DeBruijnError: FreeIndex " + name.deBruijnIndex());
          }
          stack.push(new Frame(body, level + 1));
        }
        case UplcAst.Term.Apply(var function, var argument) -> {
          stack.push(new Frame(argument, level));
          stack.push(new Frame(function, level));
        }
        case UplcAst.Term.Force(var body) -> stack.push(new Frame(body, level));
        case UplcAst.Term.Delay(var body) -> stack.push(new Frame(body, level));
        case UplcAst.Term.Constr(var tag, var fields) -> {
          // Full (dijkstraPV on): a free variable in a field fails even when never forced.
          if (full) {
            for (UplcAst.Term field : fields) {
              stack.push(new Frame(field, level));
            }
          }
        }
        case UplcAst.Term.Case(var scrutinee, var branches) -> {
          // Full (dijkstraPV on): the scrutinee and every branch body are in scope too, at the
          // case's own level — a branch's leading lambdas bind its fields as usual, exactly as
          // upstream's {@code go lvl} per branch (the {@code bindings} list binds nothing).
          if (full) {
            stack.push(new Frame(scrutinee, level));
            for (UplcAst.Term.Branch branch : branches) {
              stack.push(new Frame(branch.body(), level));
            }
          }
        }
        default -> {
          // Constant, Builtin, Error: nothing to check (upstream wildcard).
        }
      }
    }
  }

  /**
   * Upstream's {@code EvaluationError} constructor {@code InvalidReturnValue}: the evaluation
   * finished, but the result is not one the script's language accepts. The message is upstream's
   * {@code Pretty} text ({@code PlutusLedgerApi/Common/Eval.hs:77-80} at {@code 0768946c}).
   */
  static final class InvalidReturnValue extends RuntimeException {
    InvalidReturnValue() {
      super(
          "InvalidReturnValue: The evaluation finished but the result value is not valid. Plutus V3"
              + " scripts must return BuiltinUnit. Returning any other value is considered a"
              + " failure.");
    }
  }

  /**
   * The <b>budget-independent logical phase-2 verdict</b>: re-evaluate every redeemer in
   * <b>counting mode</b> (no declared-exUnits ceiling) and report whether every script <em>succeeds
   * logically</em> — i.e. terminates without an evaluation error. This is the canonical "is this
   * transaction phase-2-valid?" question with the budget number factored out: bean's counting-mode
   * result is byte-exact with the canonical cardano-ledger/plutus evaluator (verified per-builtin
   * vs {@code ctxdump tallyv1v2}), so a {@code true} here means bean and the node <em>agree the
   * script is valid</em>, independent of how much budget it consumes.
   *
   * <p><b>Harness util (not wired into any classification).</b> {@link #evaluateScripts} runs
   * <em>restricting</em> mode (the redeemer's declared {@code exUnits} as the ceiling) — the
   * consensus path the live node enforces. This is a separate, read-only counting-mode
   * re-evaluation, useful when a from-genesis-replay analysis wants the logical verdict with the
   * budget number factored out (e.g. to confirm a pre-Conway over-count is a still-open {@code
   * ScriptContext}-reconstruction residual, not a logical divergence — see
   * lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md). It is <b>not</b> used to
   * reclassify any soak counter: a budget over-count of a logically-valid script is a genuine
   * safe-direction over-count, to be fixed by pinning the reconstruction difference, not hidden.
   *
   * <p>This does not touch {@link #evaluateScripts} (the live enforce path stays byte-identical and
   * still rejects an over-budget redeemer). Returns {@code false} if any redeemer's script throws a
   * real evaluation error (a genuine phase-2 failure) or cannot be resolved, exactly as {@code
   * evaluateScripts} would mark it invalid.
   */
  public static boolean logicallyValidCounting(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor) {
    List<WitnessSet.PlutusScript> allScripts = new ArrayList<>();
    allScripts.addAll(witnessSet.plutusV1Scripts());
    allScripts.addAll(witnessSet.plutusV2Scripts());
    allScripts.addAll(witnessSet.plutusV3Scripts());

    List<WitnessSet.Redeemer> redeemers = witnessSet.redeemers();
    if (redeemers.isEmpty()) {
      return true; // no phase-2 scripts to run
    }
    PlutusRules rules = plutusRules(LeiosPrototype.active()); // as evaluateScripts
    int plutusMajor = rules.protocolVersion(protocolMajor);
    for (WitnessSet.Redeemer redeemer : redeemers) {
      WitnessSet.PlutusScript script = findScript(redeemer, tx, allScripts, utxo);
      if (script == null) {
        return false; // unresolved — the restricting path marks this invalid too
      }
      try {
        CostModelParamOrder.PlutusLanguage evalLanguage = decodeLanguage(script.language());
        byte[] flat = scriptFlat(script.cborReadOnly(), script.language());
        ProgramKey cacheKey =
            new ProgramKey(BytesKey.of(script.scriptHash()), evalLanguage, plutusMajor, rules);
        PlutusProgramCache.Entry cached = PlutusProgramCache.lookup(cacheKey, flat);
        UplcAst.Program program;
        PlutusProgramCache.ScopeFailed cachedScopeFailure = null;
        PlutusProgramCache.Decoded tierAnchor = null;
        boolean freshDecode = false;
        if (cached instanceof PlutusProgramCache.DecodeFailed) {
          return false;
        } else if (cached instanceof PlutusProgramCache.Decoded decoded) {
          program = decoded.program();
          tierAnchor = decoded;
        } else if (cached instanceof PlutusProgramCache.ScopeFailed scopeFailed) {
          program = scopeFailed.program();
          cachedScopeFailure = scopeFailed;
        } else {
          try {
            program = UplcFlatDecoder.decode(flat, evalLanguage, plutusMajor, rules);
          } catch (RuntimeException e) {
            PlutusProgramCache.install(
                cacheKey, new PlutusProgramCache.DecodeFailed(flat, e.getMessage()));
            throw e;
          }
          freshDecode = true;
        }
        UplcAst.Term applied =
            ScriptContextBuilder.apply(
                program,
                script.language(),
                redeemer,
                tx,
                witnessSet,
                utxo,
                slotTime,
                protocolMajor);
        // Counting mode: bound by maxTxExUnits (or the 10B/14M Conway default when unset) so a
        // script that merely needs more than its (historical) declared budget still evaluates to
        // completion while a non-terminating script cannot spin forever. Same deployed/PV-correct
        // cost model as the restricting path (the per-builtin costs are budget-mode-independent).
        ExBudget ceiling =
            (pparams != null && pparams.maxTxExUnitsSteps() > 0 && pparams.maxTxExUnitsMem() > 0)
                ? new ExBudget(pparams.maxTxExUnitsSteps(), pparams.maxTxExUnitsMem())
                : new ExBudget(10_000_000_000L, 14_000_000L);
        CostModel counting = costModelFor(script.language(), pparams, ceiling, plutusMajor);
        // Same upstream scope check as the restricting path (evaluateScriptCounting).
        if (cachedScopeFailure != null) {
          throw new IllegalArgumentException(cachedScopeFailure.message());
        }
        if (freshDecode) {
          try {
            checkScope(applied, rules, plutusMajor);
          } catch (RuntimeException e) {
            PlutusProgramCache.install(
                cacheKey, new PlutusProgramCache.ScopeFailed(flat, program, e.getMessage()));
            throw e;
          }
          PlutusProgramCache.Entry installed =
              PlutusProgramCache.install(cacheKey, new PlutusProgramCache.Decoded(flat, program));
          if (installed instanceof PlutusProgramCache.Decoded decoded) {
            tierAnchor = decoded;
          }
        }
        CekMachine.MachineParameters parameters =
            new CekMachine.MachineParameters(rules, plutusMajor, program.version());
        // Upstream's evaluateScriptCounting runs the same result check as the restricting mode.
        UplcAst.Term[] tierArgs =
            tierAnchor == null
                ? null
                : tierArguments(
                    script.language(),
                    redeemer,
                    tx,
                    witnessSet,
                    utxo,
                    slotTime,
                    protocolMajor,
                    null);
        CekMachine.CekValue tierValue =
            evaluateTier(
                    tierAnchor,
                    program.term(),
                    tierArgs,
                    applied,
                    counting,
                    parameters,
                    prefixRecordCeiling(pparams),
                    () -> costModelFor(script.language(), pparams, ceiling, plutusMajor))
                .result()
                .value();
        requireValidResult(script.language(), tierValue);
      } catch (Throwable e) {
        if (e instanceof Error error) {
          throw error;
        }
        return false; // any evaluation error or budget ceiling breach fails closed
      }
    }
    return true;
  }

  /**
   * One script run by {@link #evaluateWithArguments}: whether it passed, the budget it spent (zero
   * when it did not finish), and why it failed (empty when it passed).
   */
  public record ScriptRun(boolean passed, ExBudget budget, String error) {}

  /**
   * The evaluate-with-context entry of Dijkstra phase 2 (Plutus V4 step L5): run ONE Plutus script
   * applied to {@code arguments}, the {@code Data} values its language's calling convention takes,
   * already built by the caller (PlutusV4: the one V4 {@code ScriptContext}; PlutusV1 to V3: {@link
   * #legacyArguments}), under the plutus release of {@code generation} ({@link #plutusRules}) and
   * within the redeemer's declared execution units (restricting mode), as cardano-ledger's {@code
   * evalPlutusScripts} runs each collected script ({@code 505fa722} {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:184-203}).
   *
   * <p>The script passes iff its flat program decodes for its language at the plutus protocol
   * version, it evaluates without error within the budget, and its result is one its language
   * accepts ({@link #requireValidResult}). A PlutusV4 script is decoded and evaluated as PlutusV3
   * ({@link #evaluatorLanguage}; {@code Language.hs:582-601}), so it must end in unit: Plutus V4
   * step E5, met by the shared result check.
   *
   * <p>Unlike {@link #evaluateScripts}, the cost model is never the variant-E default: a language
   * with no deployed vector is the collect failure {@code NoCostModel} ({@code
   * Alonzo/Plutus/Evaluate.hs:155}), which the caller reports before any script runs, so calling
   * this without one is a caller error.
   *
   * @throws IllegalStateException when {@code pparams} deploys no cost model for the language
   */
  public static ScriptRun evaluateWithArguments(
      WitnessSet.PlutusScript script,
      List<byte[]> arguments,
      long exUnitsMem,
      long exUnitsSteps,
      ProtocolParams pparams,
      int protocolMajor,
      LeiosPrototype generation) {
    return evaluateWithArguments(
        script, arguments, exUnitsMem, exUnitsSteps, pparams, protocolMajor, generation, null);
  }

  /**
   * As {@link #evaluateWithArguments(WitnessSet.PlutusScript, List, long, long, ProtocolParams,
   * int, LeiosPrototype)}, sharing flat-decoded programs across the calls of one evaluation through
   * {@code decodedPrograms} (a per-evaluation {@link IdentityHashMap}, as in {@link
   * #evaluateScripts}): redeemers invoking the same script instance decode it once. A {@code null}
   * cache decodes every script.
   */
  public static ScriptRun evaluateWithArguments(
      WitnessSet.PlutusScript script,
      List<byte[]> arguments,
      long exUnitsMem,
      long exUnitsSteps,
      ProtocolParams pparams,
      int protocolMajor,
      LeiosPrototype generation,
      Map<WitnessSet.PlutusScript, UplcAst.Program> decodedPrograms) {
    if (!hasCostModel(script.language(), pparams)) {
      throw new IllegalStateException(
          "NoCostModel: no deployed cost model for Plutus" + script.language());
    }
    PlutusRules rules = plutusRules(generation);
    int plutusMajor = rules.protocolVersion(protocolMajor);
    ExBudget declared = new ExBudget(exUnitsSteps, exUnitsMem);
    try {
      UplcAst.Program program = decodedPrograms != null ? decodedPrograms.get(script) : null;
      boolean scopeChecked = program != null;
      ProgramKey cacheKey = null;
      byte[] cacheFlat = null;
      PlutusProgramCache.ScopeFailed cachedScopeFailure = null;
      PlutusProgramCache.Decoded tierAnchor =
          program == null
              ? null
              : lookupTierAnchor(script, decodeLanguage(script.language()), plutusMajor, rules);
      if (program == null) {
        byte[] flat;
        try {
          flat = scriptFlat(script.cborReadOnly(), script.language());
        } catch (RuntimeException e) {
          throw new ValidationException(
              "ValidationTagMismatch: malformed Plutus script bytes for "
                  + script.language()
                  + ": "
                  + e.getMessage());
        }
        CostModelParamOrder.PlutusLanguage evalLanguage = decodeLanguage(script.language());
        ProgramKey key =
            new ProgramKey(BytesKey.of(script.scriptHash()), evalLanguage, plutusMajor, rules);
        PlutusProgramCache.Entry cached = PlutusProgramCache.lookup(key, flat);
        if (cached instanceof PlutusProgramCache.DecodeFailed failed) {
          throw new ValidationException(
              "ValidationTagMismatch: malformed Plutus script bytes for "
                  + script.language()
                  + ": "
                  + failed.message());
        } else if (cached instanceof PlutusProgramCache.Decoded decoded) {
          program = decoded.program();
          scopeChecked = true;
          tierAnchor = decoded;
        } else if (cached instanceof PlutusProgramCache.ScopeFailed scopeFailed) {
          program = scopeFailed.program();
          cachedScopeFailure = scopeFailed;
        } else {
          try {
            program = UplcFlatDecoder.decode(flat, evalLanguage, plutusMajor, rules);
          } catch (RuntimeException e) {
            PlutusProgramCache.install(
                key, new PlutusProgramCache.DecodeFailed(flat, e.getMessage()));
            throw new ValidationException(
                "ValidationTagMismatch: malformed Plutus script bytes for "
                    + script.language()
                    + ": "
                    + e.getMessage());
          }
          cacheKey = key;
          cacheFlat = flat;
        }
      }
      UplcAst.Term applied = program.term();
      for (byte[] argument : arguments) {
        applied =
            new UplcAst.Term.Apply(
                applied, new UplcAst.Term.Constant(new UplcAst.Const.DataValue(argument)));
      }
      CostModel cost = costModelFor(script.language(), pparams, declared, plutusMajor);
      // Same upstream scope check as evaluateScripts (fail closed inside the try).
      if (!scopeChecked) {
        if (cachedScopeFailure != null) {
          throw new IllegalArgumentException(cachedScopeFailure.message());
        }
        try {
          checkScope(applied, rules, plutusMajor);
        } catch (RuntimeException e) {
          if (cacheKey != null) {
            PlutusProgramCache.install(
                cacheKey, new PlutusProgramCache.ScopeFailed(cacheFlat, program, e.getMessage()));
          }
          throw e;
        }
        if (decodedPrograms != null) {
          decodedPrograms.put(script, program);
        }
        if (cacheKey != null) {
          PlutusProgramCache.Entry installed =
              PlutusProgramCache.install(
                  cacheKey, new PlutusProgramCache.Decoded(cacheFlat, program));
          if (installed instanceof PlutusProgramCache.Decoded decoded) {
            tierAnchor = decoded;
          }
        }
      }
      CekMachine.MachineParameters parameters =
          new CekMachine.MachineParameters(rules, plutusMajor, program.version());
      UplcAst.Term[] tierArgs = constTermArgs(arguments);
      CekMachine.EvalResult result =
          evaluateTier(
                  tierAnchor,
                  program.term(),
                  tierArgs,
                  applied,
                  cost,
                  parameters,
                  prefixRecordCeiling(pparams),
                  () -> costModelFor(script.language(), pparams, declared, plutusMajor))
              .result();
      requireValidResult(script.language(), result.value());
      return new ScriptRun(true, result.budget(), "");
    } catch (Throwable e) {
      // Match evaluateScripts: host failures must never become ledger verdicts.
      if (e instanceof Error error) {
        throw error;
      }
      return new ScriptRun(
          false, ExBudget.ZERO, e.getMessage() == null ? e.toString() : e.getMessage());
    }
  }

  /**
   * Whether a PlutusV4 script is among the scripts {@code tx} can run from the UTxO: a reference
   * script on one of its spending or reference inputs, resolved in {@code utxo}. Upstream's {@code
   * txscripts} is the witness scripts and exactly these reference scripts (cardano-ledger {@code
   * 7e72138b4b} {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:123,165}), and a
   * PlutusV4 one runs under the Dijkstra context ({@code Dijkstra/TxInfo.hs:292-324, :567-620}) for
   * every purpose. This evaluator has no PlutusV4 context ({@link ScriptContextBuilder}), so a
   * transaction for which this holds is the Dijkstra phase 2's to judge. A V4 <em>witness</em>
   * script (key 8) never reaches here: the Dijkstra projection keeps that transaction as raw parts.
   *
   * <p>An input {@code utxo} does not hold is skipped: input resolution reports it.
   */
  public static boolean hasPlutusV4ReferenceScript(
      Transaction tx, Map<Transaction.Input, UtxoEntry> utxo) {
    if (tx == null || utxo == null) {
      return false;
    }
    for (Transaction.Input input : tx.readInputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry != null
          && entry.referenceScript() != null
          && entry.referenceScript().language() == WitnessSet.PlutusScript.Language.V4) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code pparams} deploy a cost-model vector for {@code language}'s cost model id. */
  public static boolean hasCostModel(
      WitnessSet.PlutusScript.Language language, ProtocolParams pparams) {
    return pparams != null && pparams.costModels().containsLanguage(costModelLanguageId(language));
  }

  /**
   * The arguments a PlutusV1, V2 or V3 script is applied to, exactly as {@link
   * ScriptContextBuilder#apply} applies them: a V1/V2 spending script takes (datum, redeemer,
   * context), any other V1/V2 script (redeemer, context), a V3 script the context alone; an absent
   * datum or redeemer is unit. For {@link #evaluateWithArguments}.
   *
   * @throws ScriptContextBuilder.ContextError for a translation the ledger refuses
   * @throws IllegalArgumentException for PlutusV4, whose context the Dijkstra builders make
   */
  /**
   * The redeemer-independent script-context state of one legacy (V1/V2/V3) transaction: sorted
   * inputs, datums, mint policies, withdrawal/voter orderings and the per-language {@code TxInfo}.
   * Wraps the package-private {@link ScriptContextBuilder.TxContextCache} so Dijkstra callers can
   * share one cache across a level's V1/V2/V3 redeemers instead of rebuilding it per redeemer.
   */
  public static final class LegacyContextCache {
    final ScriptContextBuilder.TxContextCache contexts;

    public LegacyContextCache(
        Transaction tx,
        WitnessSet witnessSet,
        Map<Transaction.Input, UtxoEntry> utxo,
        SlotTime slotTime,
        int protocolMajor) {
      this.contexts =
          new ScriptContextBuilder.TxContextCache(tx, witnessSet, utxo, slotTime, protocolMajor);
    }
  }

  public static List<byte[]> legacyArguments(
      WitnessSet.PlutusScript.Language language,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor) {
    return legacyArguments(language, redeemer, tx, witnessSet, utxo, slotTime, protocolMajor, null);
  }

  /**
   * As {@link #legacyArguments(WitnessSet.PlutusScript.Language, WitnessSet.Redeemer, Transaction,
   * WitnessSet, Map, SlotTime, int)} sharing one {@link LegacyContextCache} across the redeemers of
   * a transaction ({@code null} builds everything fresh per redeemer, as before).
   */
  public static List<byte[]> legacyArguments(
      WitnessSet.PlutusScript.Language language,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      LegacyContextCache cache) {
    if (language == WitnessSet.PlutusScript.Language.V4) {
      throw new IllegalArgumentException(
          "a PlutusV4 script's ScriptContext is the Dijkstra one (ledger-dijkstra"
              + " V4TxInfoBuilder)");
    }
    ScriptContextBuilder.TxContextCache txContexts = cache == null ? null : cache.contexts;
    byte[] redeemerData = orUnit(redeemer.redeemerCbor());
    byte[] spendingDatum =
        ScriptContextBuilder.resolveSpendingDatum(redeemer, tx, utxo, witnessSet, txContexts);
    byte[] context =
        ScriptContextBuilder.buildContext(
            language, redeemer, tx, witnessSet, utxo, slotTime, protocolMajor, txContexts);
    if (language == WitnessSet.PlutusScript.Language.V3) {
      return List.of(context);
    }
    return redeemer.tag() == WitnessSet.Redeemer.Tag.SPEND
        ? List.of(orUnit(spendingDatum), redeemerData, context)
        : List.of(redeemerData, context);
  }

  /**
   * {@code getSpendingDatum} of a spending redeemer ({@code getBabbageSpendingDatum},
   * cardano-ledger {@code a8202cd7f3} {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:96-102}): the spent output's inline datum,
   * or the witness datum its hash names; {@code null} otherwise, and for every other purpose. The
   * datum {@link ScriptContextBuilder} puts in a V3 {@code SpendingScript}, here for the V4 one.
   */
  public static byte[] spendingDatum(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      WitnessSet witnessSet) {
    return ScriptContextBuilder.resolveSpendingDatum(redeemer, tx, utxo, witnessSet);
  }

  /** {@code Data} unit ({@code Constr 0 []}) for an absent datum or redeemer, as the builder's. */
  private static byte[] orUnit(byte[] data) {
    return data != null ? data : ScriptDataBuilder.constr(0, List.of());
  }

  /**
   * The plutus release whose rules phase 2 follows under the Leios prototype {@code generation}:
   * plutus 1.71.0.0 from rc-2026w41 on, plutus 1.68.0.0 before (the live testnet, and every process
   * that arms no later generation). cardano-ledger hands plutus its own protocol version unchanged
   * ({@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577}; {@code :520-532} in
   * the relays' tree; the same at {@code d93c6546} and {@code 505fa722}), so which rules hold at
   * protocol version 12 is the linked release's: {@code 505fa722} requires plutus-ledger-api 1.71
   * ({@code eras/dijkstra/impl/cardano-ledger-dijkstra.cabal:219}), while {@code d93c6546}'s CHaP
   * index-state ({@code cabal.project:48-50}, 2026-09-02) predates 1.71. The generation, never the
   * protocol version alone, selects them.
   */
  static PlutusRules plutusRules(LeiosPrototype generation) {
    if (generation.atLeast(LeiosPrototype.W49)) {
      return PlutusRules.DIJKSTRA_1_73;
    }
    return generation.atLeast(LeiosPrototype.W42)
        ? PlutusRules.DIJKSTRA_1_71
        : PlutusRules.LEGACY_1_68;
  }

  /**
   * As {@link #costModelFor(WitnessSet.PlutusScript.Language, ProtocolParams, ExBudget, int)} at
   * the {@link #DEFAULT_PROTOCOL_MAJOR} (the current deployed Conway tip). Retained for
   * callers/tests that do not track the protocol version.
   */
  static CostModel costModelFor(
      WitnessSet.PlutusScript.Language language, ProtocolParams pparams, ExBudget limit) {
    return costModelFor(language, pparams, limit, DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * Build the restricting-mode {@link CostModel} a script of {@code language} must be costed with
   * at protocol-major version {@code protocolMajor}, bounded by the redeemer's declared {@code
   * limit}.
   *
   * <p>If the active protocol parameters carry a deployed cost model for the script's Plutus
   * language (the on-chain {@code cost_models} vector), the model is reconstructed from it — the
   * consensus-correct path, for <em>all</em> Plutus versions (G4). The flat vector is folded onto
   * the structural shape the deployed protocol version dictates: PlutusV3 → variant-E (a 350↔350
   * bijection); PlutusV1/V2 → the legacy integer-division shape, variant A/B/D selected by {@code
   * protocolMajor} ({@code <9 → A}, {@code 9–10 → B}, {@code ≥11 → D}) — mirroring upstream {@code
   * PlutusLedgerApi.V{1,2}.EvaluationContext.toSemVar}. The V1/V2 templates carry the 10 legacy
   * integer-division leaves ({@code divideInteger}/{@code modInteger}/{@code
   * quotientInteger}/{@code remainderInteger}), so the deployed vector folds on with <strong>no
   * {@code maxBound} padding</strong> — fixing the variant-E fallback's tiny over-budget that
   * false-"budget exhausted" a real V1/V2 division script (observed live at Preview slot 115548977;
   * from-genesis preprod soak's ~16k safe-direction V2 divergences — see ADR-0027).
   *
   * <p>A language the deployed cost models leave out has no model: upstream's script collection
   * fails with {@code NoCostModel} ({@code a8202cd7f3} {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:159}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :188}), so this throws rather than cost the script under
   * a template (X60). Only when bean holds no cost models at all — {@code pparams} is {@code null}
   * (some callers pass null), pre-Conway snapshots, or pparams that never carried cost models
   * ({@link #costModelsKnown}) — does it fall back to the default variant-E model (byte-identical
   * to bean's pre-A4 behaviour; V3-shaped, the safe last resort).
   *
   * @throws IllegalStateException {@code NoCostModel} when bean holds cost models and none for
   *     {@code language}
   */
  static CostModel costModelFor(
      WitnessSet.PlutusScript.Language language,
      ProtocolParams pparams,
      ExBudget limit,
      int protocolMajor) {
    return costModelFor(language, pparams, limit, protocolMajor, configuredTextMeasure());
  }

  /**
   * As {@link #costModelFor(WitnessSet.PlutusScript.Language, ProtocolParams, ExBudget, int)}, with
   * the {@code Text} measure mode chosen (NDC-1). The variant-E fallback (bean holds no cost
   * models) measures text by bytes in either mode.
   */
  /**
   * Memoized reconstruction of the deployed cost model: rebuilding {@link
   * CostModelFromFlat.CostModelParts} from the flat on-chain vector on every redeemer dominates
   * multi-script transactions, but the result depends only on the ({@code CostModels} content,
   * protocol major, language) triple — which is constant across a transaction's redeemers (and
   * usually across whole blocks). A single volatile entry is enough: concurrent rebuilds are benign
   * (the holder is immutable and safely published), and a miss simply rebuilds.
   */
  private static final class CostModelCache {
    final WitnessSet.PlutusScript.Language language;
    final int protocolMajor;
    final CostModelFromFlat.CostModelTemplate template;
    final long[] flatVector;
    final CostModelFromFlat.CostModelParts parts;

    CostModelCache(
        WitnessSet.PlutusScript.Language language,
        int protocolMajor,
        CostModelFromFlat.CostModelTemplate template,
        long[] flatVector,
        CostModelFromFlat.CostModelParts parts) {
      this.language = language;
      this.protocolMajor = protocolMajor;
      this.template = template;
      this.flatVector = flatVector;
      this.parts = parts;
    }

    boolean matches(
        WitnessSet.PlutusScript.Language language,
        int protocolMajor,
        CostModelFromFlat.CostModelTemplate template,
        long[] flatVector) {
      return this.language == language
          && this.protocolMajor == protocolMajor
          && this.template == template
          && Arrays.equals(this.flatVector, flatVector);
    }
  }

  private static volatile CostModelCache COST_MODEL_CACHE;

  /**
   * HC31: when {@code true}, a failed redeemer's explanation (the {@link Result#errors()} line, the
   * mempool rejection detail, {@code Phase2Diagnostics}) carries the script's {@code trace} log:
   * the redeemer is re-run on the plain interpreter with a trace log (upstream Verbose mode) and
   * its messages are appended. Default false: no re-run, nothing collected (Quiet). Read per
   * failure; the verdict is the first run's either way. CLI: {@code --plutus-trace-failures}.
   */
  public static final String TRACE_FAILURES_PROPERTY = "cardano.bean.plutus.traceFailures";

  /** The most trace messages, and characters, one explanation carries. */
  private static final int TRACE_MAX_MESSAGES = 64;

  private static final int TRACE_MAX_CHARS = 4096;

  /**
   * The {@code trace} suffix of a failure explanation, or {@code ""} when {@link
   * #TRACE_FAILURES_PROPERTY} is off or the redeemer failed before it could be evaluated.
   */
  static String traceExplanation(
      UplcAst.Term term,
      CekMachine.MachineParameters params,
      java.util.function.Supplier<CostModel> cost) {
    if (term == null || cost == null || !Boolean.getBoolean(TRACE_FAILURES_PROPERTY)) {
      return "";
    }
    List<String> log;
    try {
      log = traceLog(term, params, cost.get());
    } catch (RuntimeException e) {
      return " [trace unavailable: " + e.getMessage() + "]";
    }
    return " [trace: " + renderTraceLog(log) + "]";
  }

  /**
   * Evaluate {@code term} on the plain interpreter with a trace log and return the messages in
   * order. The outcome of the run is ignored: the log is for explanation only.
   */
  static List<String> traceLog(
      UplcAst.Term term, CekMachine.MachineParameters params, CostModel cost) {
    List<String> log = new ArrayList<>();
    cost.collectTraces(log);
    try {
      CekMachine.evaluateWithinBudget(term, cost, params);
    } catch (Throwable ignored) {
      // the failure is the one being explained; its messages up to it are in the log
    }
    return log;
  }

  /** The log joined with {@code " | "}, bounded by {@link #TRACE_MAX_MESSAGES} and chars. */
  static String renderTraceLog(List<String> log) {
    if (log.isEmpty()) {
      return "none";
    }
    StringBuilder sb = new StringBuilder();
    int shown = 0;
    for (String m : log) {
      if (shown == TRACE_MAX_MESSAGES || sb.length() + m.length() > TRACE_MAX_CHARS) {
        break;
      }
      if (shown > 0) {
        sb.append(" | ");
      }
      sb.append(m);
      shown++;
    }
    if (shown < log.size()) {
      sb.append(" | ... (").append(log.size() - shown).append(" more)");
    }
    return sb.toString();
  }

  static CostModel costModelFor(
      WitnessSet.PlutusScript.Language language,
      ProtocolParams pparams,
      ExBudget limit,
      int protocolMajor,
      CostModel.TextMeasureMode textMeasure) {
    int langId = costModelLanguageId(language);
    // Read the vector straight out of the map (no per-call clone); it is never mutated, only
    // hashed and compared.
    long[] flat = pparams == null ? null : pparams.costModels().byLanguage().get(langId);
    if (flat == null) {
      if (costModelsKnown(pparams)) {
        throw new IllegalStateException(
            "NoCostModel: no deployed cost model for Plutus" + language);
      }
      return defaultCostModel(language, limit, protocolMajor, textMeasure);
    }
    // The vector is the language's own (PlutusV4: cost model 3); its names and template are those
    // of the profile that evaluates it (PlutusV4: PlutusV3's, evaluatorLanguage).
    CostModelParamOrder.PlutusLanguage order = decodeLanguage(language);
    // Select the structural template the deployed protocol version dictates (V1/V2 step A→B→D at
    // the Chang/vanRossem boundaries and F from Dijkstra; V3 is C before vanRossem, E from it, G
    // from Dijkstra — CostModelTemplate.forLanguageAndProtocol). The flat vector supplies
    // coefficients; the template supplies the cost-function shape — and the V1/V2 templates DO
    // carry the legacy integer-division leaves, so there is no maxBound padding (the G4 fix).
    CostModelFromFlat.CostModelTemplate template =
        CostModelFromFlat.CostModelTemplate.forLanguageAndProtocol(order, protocolMajor);
    CostModelCache cached = COST_MODEL_CACHE;
    CostModelFromFlat.CostModelParts parts;
    if (cached != null && cached.matches(language, protocolMajor, template, flat)) {
      parts = cached.parts;
    } else {
      parts = CostModel.fromFlatList(order, flat, template);
      COST_MODEL_CACHE = new CostModelCache(language, protocolMajor, template, flat.clone(), parts);
    }
    // Carry the same PV-keyed template as the builtin-SEMANTICS variant, not just the cost-function
    // shape: consByteString's denotation wraps the byte mod 256 under PlutusV1/V2 (variants A/B/D)
    // and is strict [0,255] under PlutusV3 (C/E). A pre-Conway V2 script passing i>255 (or i<0)
    // succeeded on-chain under the wrapping denotation, so bean must evaluate it the same way — the
    // from-genesis soak's 422 V2-SPEND CONS_BYTESTRING safe-direction false-rejects.
    return new CostModel(parts, limit, template, textMeasure);
  }

  private static final java.util.concurrent.atomic.AtomicBoolean DEFAULT_MODEL_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * The cost model when no protocol parameters, or no cost models at all, are in hand (tests,
   * conformance, diagnostics; a node judges with its ledger's parameters — the mempool skips phase
   * 2 without them, {@code Mempool.validatePhase2}). It used to be the static variant-E model for
   * every language, which evaluated a PlutusV1/V2 script (and a pre-vanRossem V3 one) with the
   * wrong builtin semantics ({@code consByteString} without its mod-256 wrap, the V3 text measure,
   * maxBound-padded division leaves). It is now the language's own variant for {@code
   * protocolMajor} with that variant's vendored default coefficients; a deployed vector can differ
   * in coefficients, so the first use logs a warning. For PlutusV3/V4 at van Rossem it is the same
   * model as before.
   */
  private static CostModel defaultCostModel(
      WitnessSet.PlutusScript.Language language,
      ExBudget limit,
      int protocolMajor,
      CostModel.TextMeasureMode textMeasure) {
    CostModelParamOrder.PlutusLanguage order = decodeLanguage(language);
    CostModelFromFlat.CostModelTemplate template =
        CostModelFromFlat.CostModelTemplate.forLanguageAndProtocol(order, protocolMajor);
    if (DEFAULT_MODEL_WARNED.compareAndSet(false, true)) {
      TIER_LOG.log(
          System.Logger.Level.WARNING,
          "[phase2] no protocol cost models in hand: evaluating with the vendored default"
              + " coefficients of each language's variant (first: Plutus"
              + language
              + " PV"
              + protocolMajor
              + " -> "
              + template
              + ")");
    }
    if (template == CostModelFromFlat.CostModelTemplate.VARIANT_E) {
      return new CostModel(limit); // the static variant-E model: byte-identical to before
    }
    CostModelFromFlat.CostModelParts parts =
        CostModel.fromFlatList(order, CostModelFromFlat.flatten(order, template), template);
    return new CostModel(parts, limit, template, textMeasure);
  }

  /**
   * Map a witness-set Plutus language to its on-chain {@code cost_models} language id ({@code
   * V1=0}, {@code V2=1}, {@code V3=2}, {@code V4=3}) — the same ids as {@link CostModels#PLUTUS_V1}
   * … {@link CostModels#PLUTUS_V4}; V1 to V3 are also {@link CostModelParamOrder.PlutusLanguage}'s.
   */
  private static int costModelLanguageId(WitnessSet.PlutusScript.Language language) {
    return switch (language) {
      case V1 -> CostModels.PLUTUS_V1;
      case V2 -> CostModels.PLUTUS_V2;
      case V3 -> CostModels.PLUTUS_V3;
      case V4 -> CostModels.PLUTUS_V4;
    };
  }

  /**
   * The language whose plutus profile evaluates a script of {@code language}: itself, except that
   * the ledger runs PlutusV4 as PlutusV3 — {@code PV3.deserialiseScript}, {@code
   * PV3.evaluateScriptRestricting}, and PlutusV3's parameter names and evaluation context for cost
   * model 3 (cardano-ledger {@code 505fa722}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:582-601}, {@code
   * Plutus/CostModels.hs:266, :289}; the same lines at the pin {@code a8202cd7f3} and {@code
   * d93c6546}). Only the cost-model VECTOR is the language's own ({@link #costModelLanguageId}).
   */
  private static WitnessSet.PlutusScript.Language evaluatorLanguage(
      WitnessSet.PlutusScript.Language language) {
    return language == WitnessSet.PlutusScript.Language.V4
        ? WitnessSet.PlutusScript.Language.V3
        : language;
  }

  /**
   * The script's ledger language as the decoder's builtin-availability gate names it (PlutusV4 as
   * PlutusV3, {@link #evaluatorLanguage}).
   *
   * <p>Upstream applies {@code builtinsAvailableIn ll pv} inside script deserialisation, so a
   * script naming a builtin its (language, protocol-version) pair does not yet enable is rejected
   * there. The gate is only worth anything if the CONSENSUS decode passes both — decoding through
   * the ungated overload leaves it inert, which is how it first landed.
   */
  static CostModelParamOrder.PlutusLanguage decodeLanguage(
      WitnessSet.PlutusScript.Language language) {
    int id = costModelLanguageId(evaluatorLanguage(language));
    return CostModelParamOrder.PlutusLanguage.forId(id)
        .orElseThrow(() -> new IllegalStateException("no param order for language id " + id));
  }

  // ── Level 2 evaluation tiers ──────────────────────────────────────────────

  /**
   * One tiered evaluation: the baseline-identical result plus the cost model that charged it (the
   * caller's in the fast path, a fresh baseline model under shadow).
   */
  private record TierOutcome(CekMachine.EvalResult result, CostModel cost) {}

  /**
   * A verdict failure from the compiled fallback's retry run: carries the retry model's spend,
   * which the caller's model total would misreport. Unwrapped inside {@link #evaluateTier}; never
   * escapes it.
   */
  private static final class TierFailure extends RuntimeException {
    final RuntimeException verdict;
    final ExBudget spent;

    TierFailure(RuntimeException verdict, ExBudget spent) {
      super(verdict);
      this.verdict = verdict;
      this.spent = spent;
    }
  }

  /**
   * Shadow flag ({@code -Dcardano.bean.plutus.shadow=true}): run every tiered evaluation against
   * the plain baseline as well, log any divergence (result class and equality, final budget,
   * exception class/message/spent), and use the baseline. Off by default; the tiers are exact by
   * construction, and shadow is the rollout backstop that proves it on live traffic.
   */
  private static final boolean TIER_SHADOW = Boolean.getBoolean("cardano.bean.plutus.shadow");

  private static final System.Logger TIER_LOG = System.getLogger(Phase2Validator.class.getName());

  /**
   * Evaluate {@code applied} — which must be {@code Apply^k(validator, args)} for the {@code args}
   * given — through the fastest available tier, throwing exactly as the plain baseline would (same
   * exception types, messages, budgets and failure points):
   *
   * <ul>
   *   <li>the compiled IR (L2b) when the cached entry is hot and the tier is cut in — arguments
   *       must all be constants (always true for script contexts);
   *   <li>the pre-evaluated prefix (L2a) when the entry carries a template for the model's variant;
   *   <li>the plain baseline otherwise (no anchor, wrong arity, tier disabled, or an argument
   *       rebuild that refused).
   * </ul>
   *
   * <p>The tiers never mix: a compiled run charges only groups, a prefix run charges the template
   * then resumes the term loop. Under shadow the tier still runs (so divergences are observed) but
   * the baseline verdict is returned.
   */
  private static TierOutcome evaluateTier(
      PlutusProgramCache.Decoded anchor,
      UplcAst.Term validator,
      UplcAst.Term[] args,
      UplcAst.Term applied,
      CostModel cost,
      CekMachine.MachineParameters params,
      ExBudget recordCeiling,
      java.util.function.Supplier<CostModel> baselineCosts) {
    // The heat count belongs to the served evaluation, not to any shadow re-run.
    int uses = anchor == null ? 0 : anchor.noteUse();
    TierOutcome fast;
    RuntimeException fastEx;
    ExBudget fastSpent;
    try {
      fast =
          runTier(
              anchor, uses, validator, args, applied, cost, params, recordCeiling, baselineCosts);
      fastEx = null;
      fastSpent = null;
    } catch (TierFailure f) {
      // The compiled fallback retried on a fresh model: the spend is the retry's, not cost's.
      fast = null;
      fastEx = f.verdict;
      fastSpent = f.spent;
    } catch (RuntimeException e) {
      fast = null;
      fastEx = e;
      // Every tier flushes its spend on all exit paths, so the total is the failure spend.
      fastSpent = cost.total();
    }
    if (!TIER_SHADOW) {
      if (fastEx != null) {
        throw fastEx;
      }
      return fast;
    }
    CostModel baseline = baselineCosts.get();
    CekMachine.EvalResult baseResult;
    RuntimeException baseEx;
    try {
      baseResult = CekMachine.evaluateWithinBudget(applied, baseline, params);
      baseEx = null;
    } catch (RuntimeException e) {
      baseResult = null;
      baseEx = e;
    }
    ExBudget baseSpent = baseline.total();
    compareTierToBaseline(
        fast == null ? null : fast.result(), fastEx, fastSpent, baseResult, baseEx, baseSpent);
    if (baseEx != null) {
      throw baseEx;
    }
    return new TierOutcome(baseResult, baseline);
  }

  /**
   * The untiered-or-tiered evaluation; throws exactly as the baseline would. {@code freshCosts}
   * rebuilds an equivalent model when a tier's internal error forces a retry (the failed attempt
   * may have charged, so the retry never reuses its model).
   */
  private static TierOutcome runTier(
      PlutusProgramCache.Decoded anchor,
      int uses,
      UplcAst.Term validator,
      UplcAst.Term[] args,
      UplcAst.Term applied,
      CostModel cost,
      CekMachine.MachineParameters params,
      ExBudget recordCeiling,
      java.util.function.Supplier<CostModel> freshCosts) {
    if (anchor != null && args != null && args.length >= 1 && args.length <= 3) {
      CompiledProgram compiled = CompiledProgram.forUses(anchor, uses);
      if (compiled != null) {
        List<UplcAst.Const> consts = constArgs(args);
        if (consts != null) {
          try {
            CekMachine.CekValue value = CompiledCek.runApplied(compiled, consts, cost, params);
            return new TierOutcome(new CekMachine.EvalResult(value, cost.total()), cost);
          } catch (CekMachine.CekException | CostModel.BudgetExhausted e) {
            // Genuine script verdicts, identical to the baseline's: propagate.
            throw e;
          } catch (RuntimeException e) {
            // An internal tier error must never convert a success into a failure — nor charge
            // one model's spend into another run: retry prefix-or-plain on a fresh model.
            TIER_LOG.log(
                System.Logger.Level.WARNING,
                "[plutus-tier] compiled run refused, falling back: " + e);
            CostModel retry = freshCosts.get();
            try {
              return runPrefixOrPlain(
                  anchor, uses, validator, args, applied, retry, params, recordCeiling);
            } catch (RuntimeException retryEx) {
              throw new TierFailure(retryEx, retry.total());
            }
          }
        }
      }
      return runPrefixOrPlain(anchor, uses, validator, args, applied, cost, params, recordCeiling);
    }
    return new TierOutcome(CekMachine.evaluateWithinBudget(applied, cost, params), cost);
  }

  /** The prefix tier (L2a), else the plain baseline. Only verdict failures escape. */
  private static TierOutcome runPrefixOrPlain(
      PlutusProgramCache.Decoded anchor,
      int uses,
      UplcAst.Term validator,
      UplcAst.Term[] args,
      UplcAst.Term applied,
      CostModel cost,
      CekMachine.MachineParameters params,
      ExBudget recordCeiling) {
    PrefixTemplate template =
        PrefixTemplate.forUses(
            anchor,
            uses,
            cost.semanticsVariant(),
            params,
            cost,
            recordCeiling,
            prefixLogCap(recordCeiling));
    if (template != null) {
      cost.chargePrefix(template, args.length);
      CekMachine.CekValue fun = CekMachine.evaluateApplied(template.value(), args, cost, params);
      return new TierOutcome(new CekMachine.EvalResult(fun, cost.total()), cost);
    }
    return new TierOutcome(CekMachine.evaluateWithinBudget(applied, cost, params), cost);
  }

  /** Argument terms for {@code evaluateWithArguments}: one Data constant per caller argument. */
  private static UplcAst.Term[] constTermArgs(List<byte[]> arguments) {
    UplcAst.Term[] args = new UplcAst.Term[arguments.size()];
    for (int i = 0; i < args.length; i++) {
      args[i] = new UplcAst.Term.Constant(new UplcAst.Const.DataValue(arguments.get(i)));
    }
    return args;
  }

  /** Constant arguments for the compiled tier; {@code null} when any argument is not constant. */
  private static List<UplcAst.Const> constArgs(UplcAst.Term[] args) {
    List<UplcAst.Const> consts = new ArrayList<>(args.length);
    for (UplcAst.Term arg : args) {
      if (!(arg instanceof UplcAst.Term.Constant(var c))) {
        return null;
      }
      consts.add(c);
    }
    return consts;
  }

  /** The prefix recorder's budget: the transaction cap, redeemer-independent. */
  private static ExBudget prefixRecordCeiling(ProtocolParams pparams) {
    if (pparams != null && pparams.maxTxExUnitsSteps() > 0 && pparams.maxTxExUnitsMem() > 0) {
      return new ExBudget(pparams.maxTxExUnitsSteps(), pparams.maxTxExUnitsMem());
    }
    return new ExBudget(10_000_000_000L, 14_000_000L);
  }

  /** The prefix recorder's entry cap: the tx step cap plus 100k, saturated to an int. */
  private static int prefixLogCap(ExBudget ceiling) {
    long steps = ceiling == null ? 10_000_000_000L : ceiling.cpu();
    long cap = steps + 100_000L;
    return cap > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) cap;
  }

  /** The global anchor for a per-transaction program hit (its cross-tx tier state). */
  private static PlutusProgramCache.Decoded lookupTierAnchor(
      WitnessSet.PlutusScript script,
      CostModelParamOrder.PlutusLanguage evalLanguage,
      int plutusMajor,
      PlutusRules rules) {
    try {
      byte[] flat = scriptFlat(script.cborReadOnly(), script.language());
      ProgramKey key =
          new ProgramKey(BytesKey.of(script.scriptHash()), evalLanguage, plutusMajor, rules);
      return PlutusProgramCache.lookup(key, flat) instanceof PlutusProgramCache.Decoded decoded
          ? decoded
          : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Fold {@code program} over its already-built argument terms, left-to-right ({@code (((p a) b)
   * c)}), exactly as {@link ScriptContextBuilder#apply} applies them — but over the terms the
   * caller already built, so no context is ever built twice.
   */
  private static UplcAst.Term applyToArguments(UplcAst.Program program, UplcAst.Term[] args) {
    UplcAst.Term applied = program.term();
    for (UplcAst.Term arg : args) {
      applied = new UplcAst.Term.Apply(applied, arg);
    }
    return applied;
  }

  /** The script's argument terms for a tier resume; {@code null} when they refuse to rebuild. */
  private static UplcAst.Term[] tierArguments(
      WitnessSet.PlutusScript.Language language,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int protocolMajor,
      ScriptContextBuilder.TxContextCache txContexts) {
    try {
      return ScriptContextBuilder.arguments(
          language, redeemer, tx, witnessSet, utxo, slotTime, protocolMajor, txContexts);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Compare a tiered outcome against its shadow baseline and log any divergence: result value class
   * and equality, final budget, exception class/message, and the failure spend. A mismatch is
   * evidence of tier drift, never a verdict change — the baseline is always returned. Returns
   * whether a divergence was reported.
   */
  static boolean compareTierToBaseline(
      CekMachine.EvalResult tier,
      RuntimeException tierEx,
      ExBudget tierSpent,
      CekMachine.EvalResult base,
      RuntimeException baseEx,
      ExBudget baseSpent) {
    boolean mismatch;
    String detail;
    if ((tierEx == null) != (baseEx == null)) {
      mismatch = true;
      detail = "one-sided failure tierEx=" + tierEx + " baseEx=" + baseEx;
    } else if (tierEx != null) {
      mismatch =
          !tierEx.getClass().equals(baseEx.getClass())
              || !String.valueOf(tierEx.getMessage()).equals(String.valueOf(baseEx.getMessage()))
              || !tierSpent.equals(baseSpent);
      detail =
          "tierEx="
              + tierEx.getClass().getSimpleName()
              + ":"
              + tierEx.getMessage()
              + " spent="
              + tierSpent
              + " baseEx="
              + baseEx.getClass().getSimpleName()
              + ":"
              + baseEx.getMessage()
              + " spent="
              + baseSpent;
    } else {
      // By value with a visited set and bounds (CekValueComparator): the record equals of a
      // closure walks its environment without a memo (exponential on shared tails) and compares
      // byte-array results by identity. An exceeded bound is "undecided", never "different".
      CekValueComparator.Outcome outcome = CekValueComparator.compare(tier.value(), base.value());
      mismatch =
          outcome == CekValueComparator.Outcome.DIFFERENT || !tier.budget().equals(base.budget());
      if (!mismatch && outcome == CekValueComparator.Outcome.UNDECIDED) {
        TIER_LOG.log(
            System.Logger.Level.INFO,
            "[plutus-tier-shadow] UNDECIDED value comparison exceeded its bound; budget equal "
                + tier.budget());
      }
      detail =
          "tierValue="
              + tier.value().getClass().getSimpleName()
              + " budget="
              + tier.budget()
              + " baseValue="
              + base.value().getClass().getSimpleName()
              + " budget="
              + base.budget();
    }
    if (mismatch) {
      TIER_LOG.log(System.Logger.Level.WARNING, "[plutus-tier-shadow] DIVERGENCE " + detail);
    }
    return mismatch;
  }

  /**
   * Diagnose an unresolved SPEND redeemer (the "no Plutus script found" path): whether the spent
   * input resolved (+ its payment credential), and the reference inputs' resolution + how many
   * carry a reference script — distinguishing a missing-UTxO-entry from a reference-script gap.
   */
  private static String diagnoseUnresolved(
      WitnessSet.Redeemer redeemer, Transaction tx, Map<Transaction.Input, UtxoEntry> utxo) {
    if (redeemer.tag() != WitnessSet.Redeemer.Tag.SPEND || utxo == null) {
      return "";
    }
    java.util.HexFormat hex = java.util.HexFormat.of();
    List<Transaction.Input> sorted = ScriptContextBuilder.sortedInputs(tx.inputs());
    StringBuilder sb = new StringBuilder(" [");
    if (redeemer.index() < sorted.size()) {
      Transaction.Input spent = sorted.get(redeemer.index());
      UtxoEntry e = utxo.get(spent);
      sb.append("spent=")
          .append(hex.formatHex(spent.txId()))
          .append('#')
          .append(spent.index())
          .append(" resolved=")
          .append(e != null);
      if (e != null) {
        sb.append(" cred=")
            .append(
                e.paymentCredential() == null
                    ? "null"
                    : hex.formatHex(e.paymentCredential().hash()));
      }
    }
    int refResolved = 0;
    int refWithScript = 0;
    for (Transaction.Input ri : tx.referenceInputs()) {
      UtxoEntry re = utxo.get(ri);
      if (re != null) {
        refResolved++;
        if (re.referenceScript() != null) {
          refWithScript++;
        }
      }
    }
    return sb.append(" refIns=")
        .append(tx.referenceInputs().size())
        .append(" refResolved=")
        .append(refResolved)
        .append(" refWithScript=")
        .append(refWithScript)
        .append(']')
        .toString();
  }

  // Forensic capture (off unless -Dcardano.bean.phase2.capture=<dir>): the first V3 script of each
  // purpose (MINT, SPEND) that errors dumps its peeled script, built ScriptContext, redeemer, and
  // the
  // resolved-vs-expected validator hash for offline diff vs the node (see
  // lode/runbooks/phase2-divergence-forensics.md). One-shot per purpose; diagnostic only — no
  // behaviour change when the property is unset.
  private static final java.util.Set<String> CAPTURED =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  private static void maybeCapture(
      WitnessSet.PlutusScript script,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      int eraMajor,
      Throwable err) {
    String dir = System.getProperty("cardano.bean.phase2.capture");
    WitnessSet.Redeemer.Tag tag = redeemer.tag();
    boolean wanted = tag == WitnessSet.Redeemer.Tag.MINT || tag == WitnessSet.Redeemer.Tag.SPEND;
    if (dir == null || !wanted || !CAPTURED.add(script.language() + "/" + tag)) {
      return;
    }
    try {
      java.util.HexFormat hex = java.util.HexFormat.of();
      // WB-11: the captured context is built at the same era major the evaluation used, so on
      // a floored chain it carries the translated (Conway) shape, not the Babbage refusal. (V3
      // scripts never evaluate below the enacted 9 — the language stays version-gated — so the
      // bootstrap-deposit gate cannot disagree here.)
      byte[] ctx =
          ScriptContextBuilder.buildContext(
              script.language(), redeemer, tx, ws, utxo, slotTime, eraMajor);
      // The validator hash the redeemer SHOULD resolve to (mint policy id, or the spent output's
      // payment credential). If this differs from script.scriptHash() bean ran the wrong script.
      String expected = expectedValidatorHash(tag, redeemer, tx, utxo);
      String body =
          "txid="
              + hex.formatHex(tx.txId())
              + "\npurpose="
              + tag
              + "\nerror="
              + err.getMessage()
              + "\nresolvedHash="
              + hex.formatHex(script.scriptHash())
              + "\nexpectedHash="
              + expected
              + "\nscriptFlat="
              + hex.formatHex(peelToFlat(script.cbor()))
              + "\ncontext="
              + hex.formatHex(ctx)
              + "\nredeemer="
              + (redeemer.redeemerCbor() == null ? "" : hex.formatHex(redeemer.redeemerCbor()))
              // The V1/V2 SPEND first argument — the resolved spending datum. Emitted so the budget
              // RCA can apply the exact (datum, redeemer, ctx) arg list both the node oracle and
              // bean's evalV1V2dep evaluate (MINT/CERT/REWARD have no datum arg ⇒ empty).
              + "\ndatum="
              + datumHexOrEmpty(redeemer, tx, utxo, ws, hex)
              + "\n";
      java.nio.file.Files.writeString(
          java.nio.file.Path.of(
              dir,
              "phase2-" + script.language() + "-" + tag.toString().toLowerCase() + "-capture.txt"),
          body);
    } catch (Exception ignore) {
      // best-effort diagnostic
    }
  }

  /**
   * The hex of the V1/V2 SPEND first argument (the resolved spending datum), or {@code ""} for a
   * non-SPEND purpose (mint/cert/reward have no datum arg). Best-effort diagnostic for the budget
   * capture — mirrors {@link ScriptContextBuilder#apply}'s {@code resolveSpendingDatum} call.
   */
  private static String datumHexOrEmpty(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      WitnessSet ws,
      java.util.HexFormat hex) {
    if (redeemer.tag() != WitnessSet.Redeemer.Tag.SPEND) {
      return "";
    }
    byte[] datum = ScriptContextBuilder.resolveSpendingDatum(redeemer, tx, utxo, ws);
    return datum == null ? "" : hex.formatHex(datum);
  }

  /** The validator hash a redeemer should resolve to (hex), or {@code "?"} if not derivable. */
  private static String expectedValidatorHash(
      WitnessSet.Redeemer.Tag tag,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo) {
    java.util.HexFormat hex = java.util.HexFormat.of();
    return switch (tag) {
      case MINT ->
          ScriptContextBuilder.isRedeemerPointerInRange(redeemer, tx)
              ? hex.formatHex(ScriptContextBuilder.mintPolicy(redeemer, tx))
              : "?";
      case SPEND -> {
        List<Transaction.Input> sorted = ScriptContextBuilder.sortedInputs(tx.inputs());
        if (utxo != null && redeemer.index() >= 0 && redeemer.index() < sorted.size()) {
          UtxoEntry e = utxo.get(sorted.get(redeemer.index()));
          if (e != null && e.paymentCredential() != null) {
            yield hex.formatHex(e.paymentCredential().hash());
          }
        }
        yield "?";
      }
      default -> "?";
    };
  }

  /**
   * L-SDH: the languages of the Plutus scripts a transaction runs — upstream's {@code
   * plutusLanguagesUsed}, which feeds the language views of the {@code script_data_hash} ({@link
   * ScriptIntegrity#scriptDataHash(byte[], java.util.Set, CostModels, int)}).
   *
   * <p>Upstream takes the languages of the Plutus scripts that are both needed and supplied
   * (cardano-ledger {@code a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:
   * 157-158}). Every such script carries exactly one redeemer on a transaction UTXOW accepts
   * ({@code hasExactSetOfRedeemers}), so the language of each redeemer's resolved script is the
   * same set. Where the two could differ — a missing or an extra redeemer — upstream rejects the
   * transaction anyway, so the choice only ever changes which failure is reported.
   *
   * @param plan the authoritative purpose plan when one was built, else {@code null} (each redeemer
   *     is then resolved exactly as {@link #evaluateScripts} resolves it)
   */
  public static java.util.Set<WitnessSet.PlutusScript.Language> plutusLanguagesUsed(
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      ScriptPurposePlan.Plan plan) {
    java.util.Set<WitnessSet.PlutusScript.Language> languages =
        java.util.EnumSet.noneOf(WitnessSet.PlutusScript.Language.class);
    if (plan != null) {
      for (ScriptPurposePlan.Purpose purpose : plan.plutusPurposes()) {
        languages.add(purpose.provider().plutus().language());
      }
      return languages;
    }
    for (WitnessSet.Redeemer redeemer : witnessSet.redeemers()) {
      WitnessSet.PlutusScript script = resolveScriptForRedeemer(redeemer, tx, witnessSet, utxo);
      if (script != null) {
        languages.add(script.language());
      }
    }
    return languages;
  }

  /**
   * Harness seam: expose the production script-resolution for a single redeemer so the single-tx
   * phase-2 RCA harness ({@code V2CtxRcaMain}) can drive the exact validator {@link #findScript}
   * would pick (witness OR reference script), with no behavioural change to production. Collects
   * the witness-set Plutus scripts exactly as {@code evaluateScripts} does, then delegates to
   * {@link #findScript}. Used by the harness to reproduce per-tx phase-2 divergences against the
   * real production resolution path.
   */
  public static WitnessSet.PlutusScript resolveScriptForRedeemer(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo) {
    List<WitnessSet.PlutusScript> allScripts = new ArrayList<>();
    allScripts.addAll(witnessSet.plutusV1Scripts());
    allScripts.addAll(witnessSet.plutusV2Scripts());
    allScripts.addAll(witnessSet.plutusV3Scripts());
    return findScript(redeemer, tx, allScripts, utxo);
  }

  /**
   * Find the Plutus script for a redeemer based on its tag and index, matching by credential hash
   * (Blake2b-224(languageTag || scriptCbor)).
   */
  private static WitnessSet.PlutusScript findScript(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      List<WitnessSet.PlutusScript> allScripts,
      Map<Transaction.Input, UtxoEntry> utxo) {
    return findScript(redeemer, tx, allScripts, utxo, null, null);
  }

  /**
   * The witness and reference scripts indexed by hash once per transaction (instead of rescanning
   * both for every redeemer). Witness scripts come first so {@code putIfAbsent} keeps the
   * witness-set script on a hash collision, and inputs precede reference inputs — exactly the order
   * {@link #resolveByHash} scanned.
   */
  private static Map<BytesKey, WitnessSet.PlutusScript> indexScriptsByHash(
      Transaction tx,
      List<WitnessSet.PlutusScript> allScripts,
      Map<Transaction.Input, UtxoEntry> utxo) {
    Map<BytesKey, WitnessSet.PlutusScript> index = new HashMap<>();
    for (WitnessSet.PlutusScript s : allScripts) {
      index.putIfAbsent(BytesKey.of(s.scriptHash()), s);
    }
    if (utxo != null) {
      for (Transaction.Input in : tx.inputs()) {
        UtxoEntry e = utxo.get(in);
        if (e != null && e.referenceScript() != null) {
          // Prefer the entry's precomputed hash over re-running Blake2b-224 (identical bytes).
          byte[] hash =
              e.referenceScriptHash() != null
                  ? e.referenceScriptHash()
                  : e.referenceScript().scriptHash();
          index.putIfAbsent(BytesKey.of(hash), e.referenceScript());
        }
      }
      for (Transaction.Input in : tx.referenceInputs()) {
        UtxoEntry e = utxo.get(in);
        if (e != null && e.referenceScript() != null) {
          // Prefer the entry's precomputed hash over re-running Blake2b-224 (identical bytes).
          byte[] hash =
              e.referenceScriptHash() != null
                  ? e.referenceScriptHash()
                  : e.referenceScript().scriptHash();
          index.putIfAbsent(BytesKey.of(hash), e.referenceScript());
        }
      }
    }
    return index;
  }

  private static WitnessSet.PlutusScript findScript(
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      List<WitnessSet.PlutusScript> allScripts,
      Map<Transaction.Input, UtxoEntry> utxo,
      Map<BytesKey, WitnessSet.PlutusScript> scriptIndex,
      ScriptContextBuilder.TxContextCache contextCache) {
    if (!ScriptContextBuilder.isRedeemerPointerInRange(redeemer, tx, contextCache)) {
      return null;
    }

    return switch (redeemer.tag()) {
      case SPEND -> {
        // The validator's hash is the spent output's payment credential. The redeemer index points
        // into the ledger's SORTED inputs (the inputs field is a set), not the raw wire order.
        List<Transaction.Input> sorted =
            contextCache != null
                ? contextCache.sortedInputs()
                : ScriptContextBuilder.sortedInputs(tx.inputs());
        if (redeemer.index() < sorted.size() && utxo != null) {
          UtxoEntry entry = utxo.get(sorted.get(redeemer.index()));
          if (entry != null && entry.paymentCredential() != null) {
            yield resolveByHash(
                entry.paymentCredential().hash(), allScripts, tx, utxo, scriptIndex);
          }
        }
        yield null;
      }
      case MINT ->
          // The validator's hash is the mint policy id AT THE REDEEMER'S INDEX — the index points
          // into the sorted distinct mint policy ids (the ledger's Mint RdmrPtr order), exactly as
          // ScriptContextBuilder builds the scriptInfo/purpose. Reuse that helper so findScript and
          // the ScriptContext agree on the policy. (The old code looped the policy ids and returned
          // the FIRST whose script resolved, ignoring the index — so every mint redeemer in a
          // multi-policy tx ran the same script; the redeemer/scriptInfo of one policy was then fed
          // to another policy's validator, failing with a spurious type error. See
          // Regression_phase2_multi_mint_script_pairing.)
          resolveByHash(
              ScriptContextBuilder.mintPolicy(redeemer, tx, contextCache),
              allScripts,
              tx,
              utxo,
              scriptIndex);
      case REWARD ->
          // The validator's hash is the withdrawn reward-account's (script) credential. The
          // redeemer
          // index points into the ledger's sorted withdrawals (ScriptContextBuilder.rewardCred).
          resolveByScriptCredential(
              ScriptContextBuilder.rewardCred(redeemer, tx, contextCache),
              allScripts,
              tx,
              utxo,
              scriptIndex);
      case CERT -> {
        // The validator's hash is the (script) credential of the cert at the redeemer's index (the
        // ledger creates a CERT redeemer only for script-credential certs, in tx order).
        List<Cert> certs = tx.certificates().certs();
        // HC10: the one Certifying-need table (getScriptWitnessConwayTxCert), shared with the
        // plan, so a deposit-less registration — which upstream never collects — resolves none.
        Credential c = ScriptPurposePlan.certScriptCredential(certs.get(redeemer.index()));
        yield resolveByScriptCredential(c, allScripts, tx, utxo, scriptIndex);
      }
      case VOTE ->
          // The validator's hash is the (script) credential of the voter at the redeemer's index
          // (DRep-script or committee-hot-script voters; ScriptContextBuilder.voteCred).
          resolveByScriptCredential(
              ScriptContextBuilder.voteCred(redeemer, tx, contextCache),
              allScripts,
              tx,
              utxo,
              scriptIndex);
      case PROPOSE ->
          // The validator's hash is the GUARDRAIL script hash of the proposal at the redeemer's
          // index — exactly the ledger's ProposingPurpose script need (Conway
          // getConwayScriptsNeeded, Cardano.Ledger.Conway.UTxO): only ParameterChange and
          // TreasuryWithdrawals with a SJust guardrails_script_hash produce a script need; the
          // index
          // points into the tx proposal procedures in wire order (the same order
          // ScriptContextBuilder
          // builds the ProposingScript scriptInfo from). Resolve it the SAME resolveByHash path as
          // SPEND/MINT — witness OR reference scripts — since the guardrail commonly ships as a
          // reference script (the witness set then carries no Plutus script at all). The old code
          // fell back to the lone witness script, which yielded null for those reference-script txs
          // (the from-genesis Preprod phase-2 soak's "no Plutus script found (tag=PROPOSE)" safe-
          // direction divergences; Regression_phase2_propose_guardrail_script_resolution).
          resolveByHash(proposalGuardrailHash(redeemer, tx), allScripts, tx, utxo, scriptIndex);
      case GUARD ->
          // The validator's hash is the script-hash credential at the redeemer's index in the
          // Dijkstra body's guards (dijkstraRedeemerPointerInverse, cardano-ledger 505fa722
          // eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1298-1317). A Conway
          // Transaction does not carry the guards, so this path resolves none and the redeemer
          // fails closed; Dijkstra phase 2 (ledger-dijkstra DijkstraPhase2) resolves it from the
          // Dijkstra body and evaluates through evaluateWithArguments.
          null;
    };
  }

  /**
   * The guardrail (proposing-policy) script hash a PROPOSE redeemer redeems: the {@code
   * guardrails_script_hash} of the proposal at the redeemer's index, present only for {@link
   * Governance.GovAction.ParameterChange} and {@link Governance.GovAction.TreasuryWithdrawals}
   * (mirrors the ledger's {@code getProposalScriptHash}). {@code null} when the index is out of
   * range or the gov action carries no guardrail — in which case {@link #resolveByHash} returns
   * {@code null} and the redeemer has no script (no PROPOSE redeemer should exist for such a
   * proposal).
   */
  private static byte[] proposalGuardrailHash(WitnessSet.Redeemer redeemer, Transaction tx) {
    List<Governance.ProposalProcedure> proposals = tx.governanceProposals();
    if (redeemer.index() < 0 || redeemer.index() >= proposals.size()) {
      return null;
    }
    return switch (proposals.get(redeemer.index()).action()) {
      case Governance.GovAction.ParameterChange pc -> pc.guardrailScriptHash().orElse(null);
      case Governance.GovAction.TreasuryWithdrawals tw -> tw.guardrailScriptHash().orElse(null);
      default -> null;
    };
  }

  /**
   * Resolve the validator from a script credential's hash (witness OR reference scripts).
   *
   * <p>PLT-4: no lone-witness-script fallback. When the credential is key-based (or absent, as for
   * key-only certificates) no script can satisfy the purpose, and when it is script-based but the
   * script is not supplied, the script is missing: evaluating the transaction's single unrelated
   * witness script against the mismatched purpose both runs the wrong validator and masks the
   * missing/extraneous script. Returning {@code null} fails the redeemer closed ({@code no Plutus
   * script found}).
   */
  private static WitnessSet.PlutusScript resolveByScriptCredential(
      Credential c,
      List<WitnessSet.PlutusScript> allScripts,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      Map<BytesKey, WitnessSet.PlutusScript> scriptIndex) {
    if (c != null && c.isScript()) {
      return resolveByHash(c.hash(), allScripts, tx, utxo, scriptIndex);
    }
    return null;
  }

  /**
   * Resolve the Plutus script whose hash is {@code targetHash}: first from the witness set, then —
   * the on-chain <b>reference script</b> pattern — from the reference scripts attached to the
   * resolved outputs of the transaction's inputs and reference inputs. A Conway validator is
   * commonly supplied this way rather than copied into the witness set.
   */
  private static WitnessSet.PlutusScript resolveByHash(
      byte[] targetHash,
      List<WitnessSet.PlutusScript> allScripts,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo,
      Map<BytesKey, WitnessSet.PlutusScript> scriptIndex) {
    if (targetHash == null) {
      return null;
    }
    if (scriptIndex != null) {
      return scriptIndex.get(BytesKey.of(targetHash));
    }
    for (WitnessSet.PlutusScript s : allScripts) {
      if (Arrays.equals(s.scriptHash(), targetHash)) {
        return s;
      }
    }
    if (utxo != null) {
      List<Transaction.Input> resolvable = new ArrayList<>(tx.inputs());
      resolvable.addAll(tx.referenceInputs());
      for (Transaction.Input in : resolvable) {
        UtxoEntry e = utxo.get(in);
        if (e != null
            && e.referenceScript() != null
            && Arrays.equals(
                e.referenceScriptHash() != null
                    ? e.referenceScriptHash()
                    : e.referenceScript().scriptHash(),
                targetHash)) {
          return e.referenceScript();
        }
      }
    }
    return null;
  }

  /**
   * P-PEEL: the flat program inside a script's bytes, unwrapped exactly as the pinned deserializer
   * unwraps it — plutus {@code 252301cb}, {@code PlutusLedgerApi/Common/SerialisedScript.hs}:
   *
   * <pre>{@code
   * (remderBS, dScript) <- CBOR.deserialiseFromBytes (scriptCBORDecoder ll pv) sScript
   * when (ll /= PlutusV1 && ll /= PlutusV2 && remderBS /= mempty) $ throwing RemainderError remderBS
   * }</pre>
   *
   * <p>{@code scriptCBORDecoder} reads <b>one</b> {@code CBOR.decodeBytes} and flat-decodes its
   * content. cborg's {@code decodeBytes} accepts only the definite heads {@code 0x40..0x5b} (no
   * {@code 0x5f} indefinite form), so anything else — raw flat, another major type, an indefinite
   * or truncated byte string — fails. Bytes after the byte string are the remainder: ignored for
   * V1/V2, refused for V3. A second wrapper is not peeled; its flat decode fails as upstream's
   * does.
   *
   * @param bytes the script's bytes as the witness set or a reference script carries them
   * @throws IllegalArgumentException when upstream's deserialisation would fail
   */
  public static byte[] scriptFlat(byte[] bytes, WitnessSet.PlutusScript.Language language) {
    if (bytes.length == 0) {
      throw new IllegalArgumentException("script: empty bytes, expected a CBOR byte string");
    }
    int head = bytes[0] & 0xFF;
    if (head < 0x40 || head > 0x5b) {
      throw new IllegalArgumentException(
          String.format("script: expected a definite CBOR byte string, got head 0x%02x", head));
    }
    int info = head & 0x1F;
    int argBytes = info < 24 ? 0 : 1 << (info - 24); // 24..27 -> 1, 2, 4, 8
    if (bytes.length < 1 + argBytes) {
      throw new IllegalArgumentException("script: truncated byte-string length");
    }
    long length = info < 24 ? info : 0;
    for (int i = 0; i < argBytes; i++) {
      length = (length << 8) | (bytes[1 + i] & 0xFF);
    }
    long start = 1L + argBytes;
    if (length < 0 || length > bytes.length - start) {
      throw new IllegalArgumentException("script: byte string runs past the end of the script");
    }
    int end = (int) (start + length);
    // V3 refuses a remainder, and so does V4, which the ledger deserialises as V3
    // (evaluatorLanguage).
    if (end != bytes.length && evaluatorLanguage(language) == WitnessSet.PlutusScript.Language.V3) {
      throw new IllegalArgumentException(
          "script: " + (bytes.length - end) + " byte(s) after the script (RemainderError)");
    }
    return Arrays.copyOfRange(bytes, (int) start, end);
  }

  /**
   * Peel every CBOR byte-string wrapper down to raw flat bytes — a <b>tooling</b> helper for
   * diagnostics and captures, which want a best-effort flat dump of whatever they are given. It is
   * not the consensus unwrap: evaluation uses {@link #scriptFlat}, which unwraps exactly one
   * wrapper as the pinned deserializer does (P-PEEL). The script <em>hash</em> is unaffected — it
   * is taken over the witness bytes as they appear (see {@code
   * WitnessSet.PlutusScript#scriptHash}).
   */
  public static byte[] peelToFlat(byte[] bytes) {
    byte[] flat = bytes;
    for (byte[] inner = tryUnwrap(flat); inner != null; inner = tryUnwrap(flat)) {
      flat = inner;
    }
    return flat;
  }

  /** If {@code b} is exactly one CBOR byte string spanning the whole buffer, return its content. */
  private static byte[] tryUnwrap(byte[] b) {
    if (b.length == 0 || ((b[0] & 0xFF) >>> 5) != 2) {
      return null; // not a CBOR byte string (major type 2)
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(b));
      MemorySegment bs = r.readByteString();
      if (r.position() != b.length) {
        return null; // trailing data → not a pure wrapper, leave as-is
      }
      return bs.toArray(ValueLayout.JAVA_BYTE);
    } catch (RuntimeException e) {
      return null; // malformed → not a wrapper we can peel
    }
  }

  /**
   * The result of phase-2 script evaluation.
   *
   * @param textMeasureDisagreements NDC-1: the redeemers that passed under the legacy {@code Text}
   *     measure (count mode) but that the semantics variant's own measure would have failed for
   *     exhausting their declared execution units; zero when the measure is enforced, at protocol
   *     major 11 and above, and on a plan-invalid result.
   */
  public record Result(
      boolean valid,
      boolean planValid,
      List<String> errors,
      ExBudget budgetUsed,
      BitSet failedRedeemers,
      int textMeasureDisagreements) {
    public Result(
        boolean valid,
        boolean planValid,
        List<String> errors,
        ExBudget budgetUsed,
        BitSet failedRedeemers) {
      this(valid, planValid, errors, budgetUsed, failedRedeemers, 0);
    }

    public Result(boolean valid, List<String> errors, ExBudget budgetUsed, BitSet failedRedeemers) {
      this(valid, true, errors, budgetUsed, failedRedeemers, 0);
    }

    public static Result planInvalid(String message, Throwable cause) {
      BitSet failed = new BitSet();
      failed.set(0);
      return new Result(
          false,
          false,
          List.of(message == null ? String.valueOf(cause) : message),
          ExBudget.ZERO,
          failed);
    }

    public static Result planInvalid(List<String> errors, BitSet failedRedeemers) {
      return new Result(false, false, List.copyOf(errors), ExBudget.ZERO, failedRedeemers);
    }
  }
}
