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
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.sentry.validator.CapturedTxFeed.CapturedTx;
import java.util.HashMap;
import java.util.Map;

/**
 * The phase-1 <b>dry-run validator</b> (ADR-0023, #74): judge a captured transaction against the
 * live ledger state at the tip with the full Conway phase-1 rules — input existence, witnesses
 * (UTXOW), value conservation, fees/min-UTxO/size, network id, and the validity interval — via the
 * reused {@link LedgerValidator}. The outcome is an at-tip {@link Verdict}: {@code accept} or
 * {@code reject(reason)}.
 *
 * <p><b>Quarantine (ADR-0023).</b> Validation runs against a <em>copy</em> of the inputs resolved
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
  public record Verdict(
      String network,
      String txId,
      String tipHash,
      long tipSlot,
      String protocolParamsHash,
      Result result,
      String rejectReason) {}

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

    // Resolve inputs (and any collateral) against the live tip into a MUTABLE COPY —
    // applyTransaction
    // spends/produces into it, so the live store is never touched (the quarantine invariant).
    Map<Transaction.Input, UtxoEntry> work = new HashMap<>(state.resolveInputs(tx.inputs()));
    Transaction.Collateral collateral = tx.collateral();
    if (collateral != null) {
      for (Transaction.Input in : collateral.inputs()) {
        state.resolve(in).ifPresent(e -> work.put(in, e));
      }
    }

    LedgerValidator validator =
        new LedgerValidator(work, state.protocolParams(), networkId, slotTime);
    try {
      // Validity interval is "at this tip" — only meaningful with a real chain point; skip at
      // origin.
      if (state.tip().isPresent()) {
        validator.requireValidityInterval(tx, tipSlot);
      }
      validator.applyTransaction(tx, witnessSet);
      return new Verdict(
          captured.network(),
          captured.txId(),
          tipHash,
          tipSlot,
          state.protocolParamsHash(),
          Result.ACCEPT,
          "");
    } catch (RuntimeException reject) {
      String reason = reject.getMessage();
      return new Verdict(
          captured.network(),
          captured.txId(),
          tipHash,
          tipSlot,
          state.protocolParamsHash(),
          Result.REJECT,
          reason != null ? reason : reject.getClass().getSimpleName());
    }
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }
}
