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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Stateless provider API for quarantined validation of one standalone Conway transaction.
 *
 * <p>The facade owns the ledger implementation details that external consumers previously had to
 * assemble themselves: standalone decoding; ordinary, collateral, and reference-input resolution; a
 * per-call write quarantine; phase-one validation; and optional phase-two evaluation. No tentative
 * spend or produced output is written to the caller's UTxO source.
 *
 * <p>{@link ValidationMode#PHASE_ONE} preserves the indexer's phase-two-deferred classification.
 * {@link ValidationMode#FULL} preserves the sentry validator's full phase-one-plus-phase-two
 * classification. A validation slot is optional because the indexer has historically had no at-tip
 * slot while the sentry validates a transaction against its current tip. Phase two always receives
 * the resolved <em>pre-spend</em> UTxO, not the quarantine after phase one has applied the
 * transaction.
 *
 * <p>Every call owns all mutable validation state, so this class is safe to invoke concurrently.
 * Thread safety of the supplied {@link InputResolver} remains its implementation's responsibility.
 * Malformed input, ledger rejection, phase-two failure, and unexpected runtime failures are
 * returned as stable {@link Outcome} values rather than leaking validator exception types.
 */
public final class LedgerDryRun {

  private LedgerDryRun() {}

  /** Whether to stop after Conway phase one or also evaluate every Plutus redeemer. */
  public enum ValidationMode {
    PHASE_ONE,
    FULL
  }

  /**
   * Stable rejection classes shared by dry-run consumers.
   *
   * <p>{@link #UNRESOLVED_INPUT} refers only to an unresolved ordinary spend input. Missing
   * collateral or reference inputs do not acquire that transient/UTxO-lag classification; if they
   * affect validation, the relevant ledger or phase-two failure is returned instead.
   */
  public enum Rejection {
    NONE,
    MALFORMED_TRANSACTION,
    UNRESOLVED_INPUT,
    PHASE_ONE,
    PHASE_TWO,
    INTERNAL_ERROR
  }

  /**
   * An immutable public transaction-input reference.
   *
   * <p>The transaction-id bytes are copied both at construction and access.
   */
  public record InputRef(byte[] transactionId, long index) {
    public InputRef {
      Objects.requireNonNull(transactionId, "transactionId");
      if (transactionId.length != 32) {
        throw new IllegalArgumentException(
            "transactionId must be 32 bytes, got " + transactionId.length);
      }
      if (index < 0) {
        throw new IllegalArgumentException("input index must be non-negative");
      }
      transactionId = transactionId.clone();
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof InputRef ref
          && index == ref.index
          && Arrays.equals(transactionId, ref.transactionId);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(index) + Arrays.hashCode(transactionId);
    }

    @Override
    public String toString() {
      return HexFormat.of().formatHex(transactionId) + "#" + index;
    }
  }

  /**
   * Resolve one UTxO entry from the caller's read-only view.
   *
   * <p>The facade invokes this for every distinct ordinary, collateral, and reference input in
   * first-appearance order. Returning empty means the entry is absent at the caller's tip.
   */
  @FunctionalInterface
  public interface InputResolver {
    Optional<UtxoEntry> resolve(InputRef input);
  }

  /**
   * One dry-run request.
   *
   * @param transactionCbor standalone Conway {@code [body, witnesses, is_valid, auxiliary_data]}
   *     CBOR; copied at construction and access
   * @param inputResolver read-only resolution at the validation tip
   * @param protocolParams active parameters, or {@code null} to preserve the relaxed phase-one path
   *     that skips parameter-dependent rules
   * @param networkId expected network id, or {@code -1} to skip network checks
   * @param slotTime slot-to-POSIX conversion used by phase-two contexts, or {@code null} for the
   *     legacy raw-slot context
   * @param validationSlot the at-tip slot for validity-interval checking, or empty to skip it
   * @param mode phase-one-only or full phase-two validation
   */
  public record Request(
      byte[] transactionCbor,
      InputResolver inputResolver,
      ProtocolParams protocolParams,
      int networkId,
      SlotTime slotTime,
      OptionalLong validationSlot,
      ValidationMode mode) {
    public Request {
      transactionCbor = Objects.requireNonNull(transactionCbor, "transactionCbor").clone();
      Objects.requireNonNull(inputResolver, "inputResolver");
      Objects.requireNonNull(validationSlot, "validationSlot");
      Objects.requireNonNull(mode, "mode");
    }

    @Override
    public byte[] transactionCbor() {
      return transactionCbor.clone();
    }
  }

  /**
   * Immutable result of one validation.
   *
   * <p>An accepted outcome has {@link Rejection#NONE}, a blank reason, and no structured error.
   * Decode, phase-two, and internal failures have no structured ledger error. A phase-one reject
   * retains its modelled {@link ConwayApplyTxErr} where the ledger supplies one, which lets a
   * consumer preserve structured diagnostics without depending on validator exceptions.
   */
  public record Outcome(
      byte[] transactionId,
      Rejection rejection,
      String reason,
      Optional<ConwayApplyTxErr> structuredError) {
    public Outcome {
      transactionId = Objects.requireNonNull(transactionId, "transactionId").clone();
      Objects.requireNonNull(rejection, "rejection");
      Objects.requireNonNull(reason, "reason");
      structuredError = Objects.requireNonNull(structuredError, "structuredError");
      if (rejection == Rejection.NONE && (!reason.isEmpty() || structuredError.isPresent())) {
        throw new IllegalArgumentException(
            "accepted outcomes must not have a reason or structured error");
      }
      if (rejection != Rejection.NONE && reason.isEmpty()) {
        throw new IllegalArgumentException("rejected outcomes must have a reason");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    /** Whether both requested validation phases accepted the transaction. */
    public boolean accepted() {
      return rejection == Rejection.NONE;
    }
  }

  /**
   * Validate one standalone transaction without mutating the caller's UTxO source.
   *
   * <p>The standalone envelope's {@code is_valid} field is decoded but does not select the result:
   * a dry run independently judges the submitted transaction. Ordinary inputs determine the
   * transient {@link Rejection#UNRESOLVED_INPUT} classification. Collateral and reference inputs
   * are still resolved into the same pre-spend view because phase-two script lookup and context
   * construction may read them.
   */
  public static Outcome validate(Request request) {
    Objects.requireNonNull(request, "request");

    ConwayTx.DecodedTransaction decoded;
    try {
      decoded = ConwayTx.decodeTransaction(request.transactionCbor);
    } catch (RuntimeException malformed) {
      return rejected(
          new byte[0],
          Rejection.MALFORMED_TRANSACTION,
          "malformed transaction: " + messageOf(malformed),
          Optional.empty());
    }

    Transaction transaction = decoded.body();
    byte[] transactionId = transaction.txId();
    try {
      Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>();
      Set<Transaction.Input> attempted = new HashSet<>();
      boolean ordinaryInputsResolved =
          resolveAll(transaction.inputs(), request.inputResolver, resolved, attempted, true);
      resolveAll(
          transaction.collateral().inputs(), request.inputResolver, resolved, attempted, false);
      resolveAll(transaction.referenceInputs(), request.inputResolver, resolved, attempted, false);

      Map<Transaction.Input, UtxoEntry> preSpend = Map.copyOf(resolved);
      OverlayUtxoMap quarantine = new OverlayUtxoMap(preSpend);
      LedgerValidator validator =
          new LedgerValidator(
              quarantine, request.protocolParams, request.networkId, request.slotTime);
      try {
        request.validationSlot.ifPresent(
            slot -> validator.requireValidityInterval(transaction, slot));
        validator.applyTransaction(transaction, decoded.witnessSet());
      } catch (ValidationException phaseOne) {
        return rejected(
            transactionId,
            ordinaryInputsResolved ? Rejection.PHASE_ONE : Rejection.UNRESOLVED_INPUT,
            messageOf(phaseOne),
            phaseOne.structuredError());
      }

      if (request.mode == ValidationMode.FULL) {
        Phase2Validator.Result phaseTwo =
            Phase2Validator.evaluateScripts(
                transaction,
                decoded.witnessSet(),
                request.protocolParams,
                preSpend,
                request.slotTime);
        if (!phaseTwo.valid()) {
          String details =
              phaseTwo.errors().isEmpty()
                  ? "redeemer(s) " + phaseTwo.failedRedeemers()
                  : String.join("; ", phaseTwo.errors());
          return rejected(
              transactionId,
              Rejection.PHASE_TWO,
              "phase-2 script failure: " + details,
              Optional.empty());
        }
      }
      return accepted(transactionId);
    } catch (RuntimeException internal) {
      return rejected(
          transactionId,
          Rejection.INTERNAL_ERROR,
          "internal validation error: " + messageOf(internal),
          Optional.empty());
    }
  }

  private static boolean resolveAll(
      List<Transaction.Input> inputs,
      InputResolver resolver,
      Map<Transaction.Input, UtxoEntry> resolved,
      Set<Transaction.Input> attempted,
      boolean classifyMissing) {
    boolean allResolved = true;
    for (Transaction.Input input : inputs) {
      if (!attempted.add(input)) {
        if (classifyMissing && !resolved.containsKey(input)) {
          allResolved = false;
        }
        continue;
      }
      Optional<UtxoEntry> entry =
          Objects.requireNonNull(
              resolver.resolve(new InputRef(input.txId(), input.index())),
              "inputResolver returned null");
      if (entry.isPresent()) {
        resolved.put(input, entry.get());
      } else if (classifyMissing) {
        allResolved = false;
      }
    }
    return allResolved;
  }

  private static Outcome accepted(byte[] transactionId) {
    return new Outcome(transactionId, Rejection.NONE, "", Optional.empty());
  }

  private static Outcome rejected(
      byte[] transactionId,
      Rejection rejection,
      String reason,
      Optional<ConwayApplyTxErr> structuredError) {
    return new Outcome(transactionId, rejection, reason, structuredError);
  }

  private static String messageOf(RuntimeException failure) {
    String message = failure.getMessage();
    return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
  }
}
