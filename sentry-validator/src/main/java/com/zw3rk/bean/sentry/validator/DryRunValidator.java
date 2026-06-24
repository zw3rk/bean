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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.sentry.validator.CapturedTxFeed.CapturedTx;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The <b>dry-run validator</b> (ADR-0025, #74 + #75): judge a captured transaction against the live
 * ledger state at the tip with the full Conway rules. Phase-1 — input existence, witnesses (UTXOW),
 * value conservation, fees/min-UTxO/size, network id, and the validity interval — via the reused
 * {@link LedgerValidator}; then phase-2 — Plutus script evaluation of the redeemers via {@link
 * Phase2Validator} (a script error or budget overrun rejects; a no-redeemer tx is
 * deferred-authorized). The outcome is an at-tip {@link Verdict}: {@code accept} or {@code
 * reject(reason)}.
 *
 * <p><b>Quarantine (ADR-0025).</b> Validation runs against a <em>copy</em> of the inputs resolved
 * from {@link LiveLedgerState} — never the live store. {@link LedgerValidator#applyTransaction}
 * spends/produces into that copy, so the live UTxO is never mutated and the dry-run can never
 * influence anything. {@code reject} means "rejected <em>at this tip</em>", never "invalid
 * everywhere": the same tx may {@code accept} once the UTxO catches up, which is why every verdict
 * carries the tip + the pparams hash it was judged under.
 *
 * <p>One validator per network (the {@code networkId} + optional {@link SlotTime} are fixed): the
 * orchestrator pairs it with that network's {@link LiveLedgerState}.
 */
public final class DryRunValidator {

  /** accept / reject — the {@code result} column of {@code sentry.tx_validation_result}. */
  public enum Result {
    ACCEPT,
    REJECT
  }

  /**
   * An at-tip verdict for one captured tx, mapping to {@code sentry.tx_validation_result} (the
   * orchestrator adds the constant {@code validation_mode='dryrun'} + the configured {@code
   * validator_node_id} when it writes the row).
   */
  /** No reject (an accept). */
  public static final String REJECT_NONE = "";

  /** A reject because an input did not resolve — a transient candidate (the UTxO may be behind). */
  public static final String REJECT_UNRESOLVED_INPUT = "unresolved_input";

  /**
   * A reject with all inputs resolved — a genuine rule violation (won't change as the tip
   * advances).
   */
  public static final String REJECT_GENUINE = "genuine";

  public record Verdict(
      String network,
      String txId,
      String tipHash,
      long tipSlot,
      String protocolParamsHash,
      Result result,
      String rejectReason,
      boolean settled,
      String rejectClass) {}

  private final int networkId;
  private final SlotTime slotTime; // null ⇒ raw-slot phase-2 context (phase-1 unaffected)

  public DryRunValidator(int networkId) {
    this(networkId, null);
  }

  public DryRunValidator(int networkId, SlotTime slotTime) {
    this.networkId = networkId;
    this.slotTime = slotTime;
  }

  /**
   * Judge one captured tx against {@code state} at its current tip. Read-only on {@code state}.
   * Never throws on a ledger-invalid tx — that is the {@code reject} outcome; an internal failure
   * is also surfaced as a reject (its message), which the {@code #76} cross-check oracle would flag
   * if it ever fired on a settled, network-accepted tx.
   */
  public Verdict validate(CapturedTx captured, LiveLedgerState state) {
    Transaction tx = captured.decoded().body();
    WitnessSet witnessSet = captured.decoded().witnessSet();
    String tipHash = state.tip().map(p -> hex(p.hash())).orElse("");
    long tipSlot = state.tip().map(p -> p.slot()).orElse(0L);
    // A verdict is "settled" (reorg-proof) iff its tip is at or below the deepest settled point —
    // i.e. no in-window reorg can change it. During live catch-up the tip is volatile (settled =
    // false); §6 re-validates those as the chain advances/reorgs.
    boolean settled =
        state.settledTip().map(s -> tipSlot <= s.slot()).orElse(state.tip().isEmpty());

    // Resolve the inputs phase-1 AND phase-2 read — spent inputs, collateral, and reference inputs
    // (a redeemer's validator may be a *reference* script in the UTxO) — into ONE read-only map.
    // This is never the live store, so validation can never mutate it (the quarantine invariant).
    Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>(state.resolveInputs(tx.inputs()));
    // Whether every spent input resolved — if not, a reject is the "unresolved_input" class (the
    // UTxO may merely be behind, §6), distinct from a genuine rule violation with all inputs
    // present.
    boolean inputsResolved = resolved.keySet().containsAll(tx.inputs());
    Transaction.Collateral collateral = tx.collateral();
    if (collateral != null) {
      resolveInto(resolved, collateral.inputs(), state);
    }
    resolveInto(resolved, tx.referenceInputs(), state);

    // Phase-1 spends/produces into a COPY (so `resolved` stays intact for the phase-2 script
    // context,
    // which reads the pre-spend resolved inputs).
    Map<Transaction.Input, UtxoEntry> work = new HashMap<>(resolved);
    LedgerValidator validator =
        new LedgerValidator(work, state.protocolParams(), networkId, slotTime);
    try {
      // Validity interval is "at this tip" — only meaningful with a real chain point; skip at
      // origin.
      if (state.tip().isPresent()) {
        validator.requireValidityInterval(tx, tipSlot);
      }
      validator.applyTransaction(tx, witnessSet); // phase-1: inputs/UTXOW/value/network/...

      // Phase-2: evaluate the Plutus scripts the redeemers select. A no-redeemer tx is
      // deferred-authorized (evaluateScripts is a no-op); a script that errors or overruns its
      // declared budget makes the verdict reject ("rejected at this tip" all the same).
      if (!witnessSet.redeemers().isEmpty()) {
        Phase2Validator.Result p2 =
            Phase2Validator.evaluateScripts(
                tx, witnessSet, state.protocolParams(), resolved, slotTime);
        if (!p2.valid()) {
          // Phase-1 already passed (all inputs resolved), so a phase-2 failure is a genuine reject.
          return reject(
              captured,
              tipHash,
              tipSlot,
              state,
              settled,
              REJECT_GENUINE,
              "phase-2 script failure: "
                  + (p2.errors().isEmpty()
                      ? "redeemer(s) " + p2.failedRedeemers()
                      : String.join("; ", p2.errors())));
        }
      }
      return new Verdict(
          captured.network(),
          captured.txId(),
          tipHash,
          tipSlot,
          state.protocolParamsHash(),
          Result.ACCEPT,
          "",
          settled,
          REJECT_NONE);
    } catch (RuntimeException reject) {
      String reason = reject.getMessage();
      return reject(
          captured,
          tipHash,
          tipSlot,
          state,
          settled,
          inputsResolved ? REJECT_GENUINE : REJECT_UNRESOLVED_INPUT,
          reason != null ? reason : reject.getClass().getSimpleName());
    }
  }

  /**
   * Resolve each input against the live tip into {@code out} (skipping any that do not resolve).
   */
  private static void resolveInto(
      Map<Transaction.Input, UtxoEntry> out,
      List<Transaction.Input> inputs,
      LiveLedgerState state) {
    for (Transaction.Input in : inputs) {
      state.resolve(in).ifPresent(e -> out.put(in, e));
    }
  }

  private static Verdict reject(
      CapturedTx captured,
      String tipHash,
      long tipSlot,
      LiveLedgerState state,
      boolean settled,
      String rejectClass,
      String reason) {
    return new Verdict(
        captured.network(),
        captured.txId(),
        tipHash,
        tipSlot,
        state.protocolParamsHash(),
        Result.REJECT,
        reason,
        settled,
        rejectClass);
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }
}
