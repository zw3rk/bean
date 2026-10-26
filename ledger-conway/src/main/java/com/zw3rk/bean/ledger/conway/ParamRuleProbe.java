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

import java.math.BigInteger;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B4 (count only): judges one admission {@link ParamShadow.Sample} against two parameter sets, rule
 * by rule, and reports which {@link ParamRule}s fail under each.
 *
 * <p>It calls the SAME rule methods the mempool's validator calls ({@link LedgerValidator}'s {@code
 * requireMinUtxo}, {@code requireMinFee}, {@code requireExUnits}, ..., whose bodies are untouched;
 * only their visibility was widened to the package), each in isolation, on a validator built over a
 * private UTxO map. Nothing here touches the mempool, its validator or its caches. A rule throws
 * {@link ValidationException} on failure; the probe records the message.
 *
 * <p>The two runs are DIFFERENTIAL (G, the parameters the mempool used, against B1). A rule that
 * also throws for a non-parameter reason (a missing collateral input, say) throws under both and
 * cancels; B4 reads only "fails under B1, not under G" (would-reject) and "fails under G, not under
 * B1" (would-admit).
 *
 * <p>One probe is for one thread: it reuses a validator per parameter set and one scratch UTxO map.
 */
public final class ParamRuleProbe {

  private final int networkId;
  private final Map<Transaction.Input, UtxoEntry> scratch = new HashMap<>();

  private ProtocolParams gKey;
  private LedgerValidator gValidator;
  private ProtocolParams b1Key;
  private LedgerValidator b1Validator;

  public ParamRuleProbe(int networkId) {
    this.networkId = networkId;
  }

  /** Judge {@code s} under {@code s.real()} (G) and {@code b1}. */
  public ParamRuleOutcome evaluate(ParamShadow.Sample s, ProtocolParams b1) {
    Mempool.Tx tx = s.tx();
    byte[] rawBody = tx.rawBody();
    byte[] rawWitnessSet = tx.rawWitnessSet();
    if (rawBody == null || rawWitnessSet == null || s.real() == null || b1 == null) {
      return ParamRuleOutcome.skipped("state");
    }
    if (s.refScriptsBytes() < 0) {
      // The mempool measured no reference-script total: a transaction the Dijkstra seam judges (its
      // own validator prices it), or one refused before the measurement (for example too many
      // witnesses, checked first in Mempool.validate).
      return ParamRuleOutcome.skipped("unmeasured");
    }
    scratch.clear();
    scratch.putAll(s.resolved());
    if (gValidator == null || gKey != s.real()) {
      gKey = s.real();
      gValidator = new LedgerValidator(scratch, gKey, networkId);
    }
    if (b1Validator == null || b1Key != b1) {
      b1Key = b1;
      b1Validator = new LedgerValidator(scratch, b1Key, networkId);
    }
    gValidator.setProtocolMajor(s.major());
    b1Validator.setProtocolMajor(s.major());

    Map<ParamRule, String> gDetail = new EnumMap<>(ParamRule.class);
    Map<ParamRule, String> b1Detail = new EnumMap<>(ParamRule.class);
    byte[] aux = tx.rawAuxiliaryData();
    long size = blockTransactionSize(rawBody, rawWitnessSet, aux);
    judge(gValidator, s, size, rawBody, rawWitnessSet, gDetail);
    judge(b1Validator, s, size, rawBody, rawWitnessSet, b1Detail);
    return new ParamRuleOutcome(
        keys(gDetail), keys(b1Detail), b1Detail, gDetail, /* skipped= */ null);
  }

  private static Set<ParamRule> keys(Map<ParamRule, String> m) {
    return m.isEmpty() ? EnumSet.noneOf(ParamRule.class) : EnumSet.copyOf(m.keySet());
  }

  /** Mirrors {@code BlockTransaction.size}: the 3-element min-fee form (see {@code Mempool}). */
  private static long blockTransactionSize(byte[] body, byte[] witnessSet, byte[] aux) {
    return 1L + body.length + witnessSet.length + (aux != null ? aux.length : 1L);
  }

  private void judge(
      LedgerValidator v,
      ParamShadow.Sample s,
      long size,
      byte[] rawBody,
      byte[] rawWitnessSet,
      Map<ParamRule, String> failed) {
    Transaction t = s.tx().transaction();
    List<WitnessSet.Redeemer> redeemers = s.tx().witnessSet().redeemers();
    ProtocolParams p = v == gValidator ? gKey : b1Key;
    try {
      v.requireMinUtxo(t);
    } catch (ValidationException e) {
      failed.put(ParamRule.MIN_UTXO, e.getMessage());
    }
    try {
      v.requireValueSize(t);
    } catch (ValidationException e) {
      failed.put(ParamRule.VALUE_SIZE, e.getMessage());
    }
    try {
      v.requireMaxTxSize(size);
    } catch (ValidationException e) {
      failed.put(ParamRule.MAX_TX_SIZE, e.getMessage());
    }
    try {
      v.requireMinFee(t, size, redeemers, s.refScriptsBytes());
    } catch (ValidationException e) {
      failed.put(feeRule(p, t, size, redeemers, s.refScriptsBytes()), e.getMessage());
    }
    try {
      v.requireRefScriptSizeCap(t, s.refScriptsBytes());
    } catch (ValidationException e) {
      failed.put(ParamRule.REF_SCRIPT_CAP, e.getMessage());
    }
    try {
      v.requireCollateralInputs(t);
    } catch (ValidationException e) {
      failed.put(ParamRule.COLLATERAL_INPUTS, e.getMessage());
    }
    if (!redeemers.isEmpty()) {
      try {
        v.requireExUnits(t, redeemers);
      } catch (ValidationException e) {
        failed.put(ParamRule.EX_UNITS_TX, e.getMessage());
      }
      try {
        v.requireCollateralRules(t);
      } catch (ValidationException e) {
        failed.put(ParamRule.COLLATERAL_PERCENT, e.getMessage());
      }
      try {
        Set<WitnessSet.PlutusScript.Language> languages =
            Phase2Validator.plutusLanguagesUsed(t, s.tx().witnessSet(), scratch, null);
        LedgerValidator.scriptIntegrityMismatch(
                rawBody, rawWitnessSet, languages, p.costModels(), s.major())
            .ifPresent(
                m ->
                    failed.put(
                        ParamRule.SCRIPT_INTEGRITY, LedgerValidator.scriptIntegrityMessage(m)));
      } catch (RuntimeException unresolved) {
        // Languages need the spent scripts; without them neither run judges this rule.
      }
    }
    for (Governance.ProposalProcedure proposal : t.governanceProposals()) {
      // LedgerValidator.requireGovernanceProposals: ProposalDepositIncorrect, judged only when the
      // parameter is set (> 0). That method also runs rules that need ledger state, so the one
      // comparison is repeated here; a test pins the two together.
      if (p.govActionDeposit() > 0 && proposal.deposit() != p.govActionDeposit()) {
        failed.put(
            ParamRule.GOV_PROPOSAL_DEPOSIT,
            "proposal deposit "
                + proposal.deposit()
                + " != govActionDeposit "
                + p.govActionDeposit());
        break;
      }
    }
    if (!t.certificates().certs().isEmpty()) {
      try {
        v.requireCertificateDeposits(t);
      } catch (ValidationException e) {
        failed.put(ParamRule.DREP_DEPOSIT, e.getMessage());
      }
    }
    if (!t.certificates().certs().isEmpty() || !t.governanceProposals().isEmpty()) {
      try {
        v.requireValueConservation(t);
      } catch (ValidationException e) {
        failed.put(ParamRule.DEPOSIT_CONSERVATION, e.getMessage());
      }
    }
  }

  /**
   * Which prefix of the minimum the fee misses: the size fee, the size plus script fee, or the full
   * minimum with the reference-script tier. Arithmetic on the same parameter object the rule used.
   */
  private static ParamRule feeRule(
      ProtocolParams p,
      Transaction t,
      long size,
      List<WitnessSet.Redeemer> redeemers,
      long refScriptsBytes) {
    BigInteger mem = BigInteger.ZERO;
    BigInteger steps = BigInteger.ZERO;
    for (WitnessSet.Redeemer r : redeemers) {
      mem = mem.add(BigInteger.valueOf(r.exUnitsMem()));
      steps = steps.add(BigInteger.valueOf(r.exUnitsSteps()));
    }
    BigInteger fee = BigInteger.valueOf(t.fee());
    try {
      if (fee.compareTo(p.minFeeExact(size, 0, BigInteger.ZERO, BigInteger.ZERO)) < 0) {
        return ParamRule.MIN_FEE_SIZE;
      }
      if (fee.compareTo(p.minFeeExact(size, 0, mem, steps)) < 0) {
        return ParamRule.MIN_FEE_SCRIPT;
      }
    } catch (ArithmeticException unrepresentable) {
      return ParamRule.MIN_FEE_SIZE;
    }
    return ParamRule.MIN_FEE_REFSCRIPT;
  }
}
