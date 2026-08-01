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

import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.sentry.validator.CapturedTxFeed.CapturedTx;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The <b>dry-run validator</b> (ADR-0025, #74 + #75): judge a captured transaction against the live
 * ledger state at the tip through the supported {@link LedgerDryRun} provider facade. The request
 * selects modelled phase one plus scripts, supplies the current tip slot and optional facade-owned
 * slot clock, and resolves exact TxOut CBOR from {@link LiveLedgerState}. The outcome is an at-tip
 * {@link Verdict}: {@code accept} or {@code reject(reason)}.
 *
 * <p><b>Quarantine (ADR-0025).</b> The provider facade owns a per-call write quarantine, so the
 * live UTxO is never mutated and the dry-run can never influence anything. {@code reject} means
 * "rejected <em>at this tip</em>", never "invalid everywhere": the same tx may {@code accept} once
 * the UTxO catches up, which is why every verdict carries the tip plus the hash paired with the
 * exact protocol-parameter CBOR used by the request.
 *
 * <p>One validator per network (the {@code networkId} plus optional {@link LedgerDryRun.SlotClock}
 * are fixed): the orchestrator pairs it with that network's {@link LiveLedgerState}.
 */
public final class DryRunValidator {

  /** accept / reject — the {@code result} column of {@code sentry.tx_validation_result}. */
  public enum Result {
    ACCEPT,
    REJECT
  }

  /** No reject (an accept). */
  public static final String REJECT_NONE = "";

  /** A reject because an input did not resolve — a transient candidate (the UTxO may be behind). */
  public static final String REJECT_UNRESOLVED_INPUT = "unresolved_input";

  /**
   * A reject with all inputs resolved — a genuine rule violation (won't change as the tip
   * advances).
   */
  public static final String REJECT_GENUINE = "genuine";

  /** The standalone transaction was malformed. */
  public static final String REJECT_MALFORMED_TRANSACTION = "malformed_transaction";

  /** Validation plumbing failed; never classify this as a settled genuine rule violation. */
  public static final String REJECT_INTERNAL_ERROR = "internal_error";

  /**
   * An at-tip verdict for one captured tx, mapping to {@code sentry.tx_validation_result} (the
   * orchestrator adds the constant {@code validation_mode='dryrun'} and the configured {@code
   * validator_node_id} when it writes the row).
   */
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
  private final LedgerDryRun.SlotClock slotClock; // null ⇒ legacy raw-slot script context

  public DryRunValidator(int networkId) {
    this(networkId, null);
  }

  public DryRunValidator(int networkId, LedgerDryRun.SlotClock slotClock) {
    this.networkId = networkId;
    this.slotClock = slotClock;
  }

  /**
   * Judge one captured tx against {@code state} at its current tip. Read-only on {@code state}.
   * Never throws on a ledger-invalid tx — that is the {@code reject} outcome; an internal failure
   * is also surfaced as a reject (its message), which the {@code #76} cross-check oracle would flag
   * if it ever fired on a settled, network-accepted tx.
   */
  public Verdict validate(CapturedTx captured, LiveLedgerState state) {
    return validate(captured, state, state::resolveRaw);
  }

  /** Judge through a bounded block-local resolver layered over the durable live state. */
  Verdict validate(
      CapturedTx captured, LiveLedgerState state, LedgerDryRun.InputResolver inputResolver) {
    Optional<LedgerStatePoint> tip = state.tip();
    String tipHash = tip.map(point -> HexFormat.of().formatHex(point.hash())).orElse("");
    long tipSlot = tip.map(LedgerStatePoint::slot).orElse(0L);
    // A verdict is "settled" (reorg-proof) iff its tip is at or below the deepest settled point —
    // i.e. no in-window reorg can change it. During live catch-up the tip is volatile (settled =
    // false); §6 re-validates those as the chain advances/reorgs.
    boolean settled =
        state.settledTip().map(point -> tipSlot <= point.slot()).orElse(tip.isEmpty());
    LiveLedgerState.ProtocolParamsSnapshot protocolParams = state.protocolParamsSnapshot();
    OptionalLong validationSlot = tip.isPresent() ? OptionalLong.of(tipSlot) : OptionalLong.empty();
    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            new LedgerDryRun.Request(
                captured.standaloneCbor(),
                inputResolver,
                protocolParams.cbor(),
                networkId,
                slotClock,
                validationSlot,
                LedgerDryRun.ValidationMode.PHASE_ONE_AND_SCRIPTS));

    if (outcome.accepted()) {
      return new Verdict(
          captured.network(),
          captured.txId(),
          tipHash,
          tipSlot,
          protocolParams.hash(),
          Result.ACCEPT,
          "",
          settled,
          REJECT_NONE);
    }
    return reject(
        captured,
        tipHash,
        tipSlot,
        protocolParams.hash(),
        settled,
        rejectClass(outcome.rejection()),
        outcome.reason());
  }

  private static String rejectClass(LedgerDryRun.Rejection rejection) {
    return switch (rejection) {
      case NONE -> REJECT_NONE;
      case UNRESOLVED_INPUT -> REJECT_UNRESOLVED_INPUT;
      case PHASE_ONE, PHASE_TWO -> REJECT_GENUINE;
      case MALFORMED_TRANSACTION -> REJECT_MALFORMED_TRANSACTION;
      case INTERNAL_ERROR -> REJECT_INTERNAL_ERROR;
    };
  }

  private static Verdict reject(
      CapturedTx captured,
      String tipHash,
      long tipSlot,
      String protocolParamsHash,
      boolean settled,
      String rejectClass,
      String reason) {
    return new Verdict(
        captured.network(),
        captured.txId(),
        tipHash,
        tipSlot,
        protocolParamsHash,
        Result.REJECT,
        reason,
        settled,
        rejectClass);
  }
}
