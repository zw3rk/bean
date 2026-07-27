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
package com.zw3rk.bean.index.validation;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Labels a captured transaction <b>accept / reject at a tip</b> through the supported, quarantined
 * Conway dry-run facade.
 *
 * <p>The consumer supplies a read-only resolver of verbatim Conway TxOut CBOR. Each validation call
 * delegates decoding, input resolution, and phase-one application to {@link LedgerDryRun}, which
 * owns a fresh write quarantine and never exposes the ledger implementation model. The raw
 * protocol-parameter CBOR and slot clock are likewise passed through the supported boundary.
 *
 * <p>A {@link ValidationResult.Reject} is a signal relative to the supplied {@link IndexPoint}, not
 * a permanent verdict. The same transaction may accept once the index catches up or at a different
 * tip. This prototype intentionally requests {@link LedgerDryRun.ValidationMode#PHASE_ONE} and
 * leaves the validation slot empty, preserving its historical phase-two-deferred and
 * validity-interval-deferred classification.
 *
 * <p>The resolver is never mutated by this class or the provider. The protocol-parameter bytes are
 * snapshotted at construction. A validator may be shared across threads when its resolver is safe
 * for concurrent reads.
 */
public final class DryRunValidator {

  private final LedgerDryRun.InputResolver inputResolver;
  private final byte[] protocolParamsCbor;
  private final int networkId;
  private final LedgerDryRun.SlotClock slotClock;

  /**
   * Construct a quarantined phase-one classifier over a raw TxOut resolver.
   *
   * @param inputResolver read-only input resolution at the validation tip
   * @param protocolParamsCbor active Conway protocol parameters as raw positional-array CBOR, or
   *     {@code null} for the historical relaxed checks
   * @param networkId expected network id, or {@code -1} to skip the network check
   * @param slotClock network slot-to-POSIX mapping, or {@code null} for the legacy raw-slot context
   */
  public DryRunValidator(
      LedgerDryRun.InputResolver inputResolver,
      byte[] protocolParamsCbor,
      int networkId,
      LedgerDryRun.SlotClock slotClock) {
    this.inputResolver = Objects.requireNonNull(inputResolver, "inputResolver");
    this.protocolParamsCbor = protocolParamsCbor == null ? null : protocolParamsCbor.clone();
    this.networkId = networkId;
    this.slotClock = slotClock;
  }

  /**
   * Dry-run one exact standalone Conway transaction and attach the local index tip/network label.
   *
   * <p>Malformed input and every provider rejection are returned as a local {@link
   * ValidationResult.Reject}; no private ledger exception or model type crosses this boundary.
   */
  public ValidationResult validateDryRun(byte[] transactionCbor, IndexPoint tip, String network) {
    Objects.requireNonNull(tip, "tip");
    Objects.requireNonNull(network, "network");

    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(
            new LedgerDryRun.Request(
                transactionCbor,
                inputResolver,
                protocolParamsCbor,
                networkId,
                slotClock,
                OptionalLong.empty(),
                LedgerDryRun.ValidationMode.PHASE_ONE));

    if (outcome.accepted()) {
      return ValidationResult.accept(outcome.transactionId(), tip, network);
    }

    LedgerDryRun.StructuredFailure failure =
        outcome
            .structuredFailure()
            .orElseThrow(() -> new IllegalStateException("rejected dry run has no failure detail"));
    return ValidationResult.reject(
        outcome.transactionId(),
        tip,
        network,
        outcome.reason(),
        rejection(failure.code()),
        failure.hardForkApplyTxErrCbor());
  }

  private static ValidationResult.Rejection rejection(LedgerDryRun.Rejection rejection) {
    return switch (rejection) {
      case MALFORMED_TRANSACTION -> ValidationResult.Rejection.MALFORMED_TRANSACTION;
      case UNRESOLVED_INPUT -> ValidationResult.Rejection.UNRESOLVED_INPUT;
      case PHASE_ONE -> ValidationResult.Rejection.PHASE_ONE;
      case PHASE_TWO -> ValidationResult.Rejection.PHASE_TWO;
      case INTERNAL_ERROR -> ValidationResult.Rejection.INTERNAL_ERROR;
      case NONE -> throw new IllegalArgumentException("accepted outcome has no rejection");
    };
  }
}
