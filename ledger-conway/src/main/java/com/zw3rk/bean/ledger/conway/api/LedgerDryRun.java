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

import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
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
 * Stateless provider API for quarantined checks of one standalone Conway transaction.
 *
 * <p>The facade owns the ledger implementation details that external consumers previously had to
 * assemble themselves: standalone decoding; ordinary, collateral, and reference-input resolution; a
 * per-call write quarantine; the modelled Conway phase-one rules; and optional Plutus-script
 * evaluation. No tentative spend or produced output is written to the caller's UTxO source.
 *
 * <p>{@link ValidationMode#PHASE_ONE} preserves the indexer's phase-two-deferred classification.
 * {@link ValidationMode#PHASE_ONE_AND_SCRIPTS} additionally evaluates the transaction's modelled
 * Plutus redeemers. This is intentionally not called “full”: the facade is not a complete
 * LocalTxSubmission admission oracle and makes no claim beyond its modelled phase-one and script
 * checks. A validation slot is optional because an indexing caller has historically had no at-tip
 * slot while a capture caller validates a transaction against its current tip. Script evaluation
 * always receives the resolved <em>pre-spend</em> UTxO, not the quarantine after phase one has
 * applied the transaction.
 *
 * <p>Every call owns all mutable validation state, so this class is safe to invoke concurrently.
 * Thread safety of the supplied {@link InputResolver} remains its implementation's responsibility.
 * Malformed input, ledger rejection, phase-two failure, and unexpected runtime failures are
 * returned as stable {@link Outcome} values rather than leaking validator exception types.
 */
public final class LedgerDryRun {

  private LedgerDryRun() {}

  /** Whether to stop after modelled Conway phase one or also evaluate modelled Plutus redeemers. */
  public enum ValidationMode {
    PHASE_ONE,
    PHASE_ONE_AND_SCRIPTS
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
   * Resolve one UTxO entry from the caller's read-only view as verbatim Conway TxOut CBOR.
   *
   * <p>The facade invokes this for every distinct ordinary, collateral, and reference input in
   * first-appearance order. Returning empty means the entry is absent at the caller's tip. A
   * returned byte array is snapshotted before the private ledger model decodes it.
   */
  @FunctionalInterface
  public interface InputResolver {
    Optional<byte[]> resolve(InputRef input);
  }

  /**
   * Facade-owned reward-account resolution for the withdrawal drain rule (#204): a withdrawal must
   * name a registered account and withdraw that account's <b>entire</b> current balance.
   *
   * <p><b>One call, whole union.</b> The transaction's distinct reward accounts are handed over
   * together and answered together. A per-account callback would let the account state move between
   * two of a transaction's withdrawals, so the rule would judge one against the pre-change state
   * and another against the post-change state — a torn view, and a verdict describing no real
   * ledger instant. Resolving the batch atomically is the caller's obligation, and it is the whole
   * reason this is not a {@code Function<byte[], OptionalLong>}.
   *
   * @see RewardAccountView#lookup
   */
  public interface RewardAccountResolver {

    /**
     * Balances for {@code rewardAccounts}, <b>positionally aligned</b> with it: element {@code i}
     * is the balance of {@code rewardAccounts.get(i)} in lovelace, or {@link OptionalLong#empty()}
     * if that account is not registered.
     *
     * <p>An unregistered account is a different thing from a registered account holding zero, and
     * the rule turns on the distinction: a 0-lovelace withdrawal from a registered empty account is
     * valid, while any withdrawal from an unregistered account is a missing-account failure.
     *
     * <p>Must return exactly one element per input account, resolved at a single instant.
     */
    List<OptionalLong> resolve(List<byte[]> rewardAccounts);
  }

  /**
   * Facade-owned slot-to-POSIX clock.
   *
   * <p>The four values define the same two-segment clock Cardano uses: Byron slots before {@code
   * shelleyFirstSlot}, then Shelley-onward slots. Millisecond durations must be positive and the
   * transition slot must be non-negative.
   */
  public record SlotClock(
      long systemStartMilliseconds,
      long shelleyFirstSlot,
      long byronSlotMilliseconds,
      long shelleySlotMilliseconds) {
    public SlotClock {
      if (shelleyFirstSlot < 0) {
        throw new IllegalArgumentException("shelleyFirstSlot must be non-negative");
      }
      if (byronSlotMilliseconds <= 0 || shelleySlotMilliseconds <= 0) {
        throw new IllegalArgumentException("slot durations must be positive");
      }
    }
  }

  /**
   * One dry-run request.
   *
   * @param transactionCbor standalone Conway {@code [body, witnesses, is_valid, auxiliary_data]}
   *     CBOR; copied at construction and access
   * @param inputResolver read-only resolution at the validation tip
   * @param protocolParamsCbor active Conway protocol parameters as raw positional-array CBOR, or
   *     {@code null} to preserve the relaxed phase-one path that skips parameter-dependent rules;
   *     copied at construction and access
   * @param networkId expected network id, or {@code -1} to skip network checks
   * @param slotClock slot-to-POSIX conversion used by script contexts, or {@code null} for the
   *     legacy raw-slot context
   * @param validationSlot the at-tip slot for validity-interval checking, or empty to skip it
   * @param mode modelled phase-one only, or phase one plus modelled Plutus scripts
   */
  public record Request(
      byte[] transactionCbor,
      InputResolver inputResolver,
      byte[] protocolParamsCbor,
      int networkId,
      SlotClock slotClock,
      OptionalLong validationSlot,
      ValidationMode mode,
      RewardAccountResolver rewardAccounts) {
    public Request {
      transactionCbor = Objects.requireNonNull(transactionCbor, "transactionCbor").clone();
      Objects.requireNonNull(inputResolver, "inputResolver");
      protocolParamsCbor = protocolParamsCbor == null ? null : protocolParamsCbor.clone();
      Objects.requireNonNull(validationSlot, "validationSlot");
      Objects.requireNonNull(mode, "mode");
    }

    /**
     * As the canonical constructor with no reward-account state (#204). A transaction carrying a
     * withdrawal cannot be decided without it — the drain rule compares the declared amount against
     * the account's live balance — so such a transaction is <b>rejected</b> rather than reported as
     * valid on the strength of a rule that could not run. Supply {@code rewardAccounts} to dry-run
     * withdrawal-bearing transactions; transactions without withdrawals are unaffected.
     */
    public Request(
        byte[] transactionCbor,
        InputResolver inputResolver,
        byte[] protocolParamsCbor,
        int networkId,
        SlotClock slotClock,
        OptionalLong validationSlot,
        ValidationMode mode) {
      this(
          transactionCbor,
          inputResolver,
          protocolParamsCbor,
          networkId,
          slotClock,
          validationSlot,
          mode,
          null);
    }

    @Override
    public byte[] transactionCbor() {
      return transactionCbor.clone();
    }

    @Override
    public byte[] protocolParamsCbor() {
      return protocolParamsCbor == null ? null : protocolParamsCbor.clone();
    }
  }

  /**
   * Stable structured rejection detail owned by this facade.
   *
   * <p>{@link #code()} is the stable consumer-facing category. When the private Conway validator
   * supplies a modelled predicate failure, {@link #hardForkApplyTxErrCbor()} contains its standard
   * LocalTxSubmission {@code HardForkApplyTxErr} wire encoding. The optional bytes are copied at
   * construction and access.
   */
  public record StructuredFailure(Rejection code, Optional<byte[]> hardForkApplyTxErrCbor) {
    public StructuredFailure {
      Objects.requireNonNull(code, "code");
      hardForkApplyTxErrCbor =
          Objects.requireNonNull(hardForkApplyTxErrCbor, "hardForkApplyTxErrCbor")
              .map(bytes -> Objects.requireNonNull(bytes, "hardForkApplyTxErrCbor value").clone());
      if (code == Rejection.NONE) {
        throw new IllegalArgumentException("a structured failure cannot have code NONE");
      }
    }

    @Override
    public Optional<byte[]> hardForkApplyTxErrCbor() {
      return hardForkApplyTxErrCbor.map(bytes -> bytes.clone());
    }
  }

  /**
   * Immutable result of one validation.
   *
   * <p>An accepted outcome has {@link Rejection#NONE}, a blank reason, and no structured failure.
   * Every reject has a facade-owned {@link StructuredFailure}; its optional wire bytes are present
   * only when the private Conway validator supplied an encodable ledger predicate failure.
   */
  public record Outcome(
      byte[] transactionId,
      Rejection rejection,
      String reason,
      Optional<StructuredFailure> structuredFailure) {
    public Outcome {
      transactionId = Objects.requireNonNull(transactionId, "transactionId").clone();
      Objects.requireNonNull(rejection, "rejection");
      Objects.requireNonNull(reason, "reason");
      structuredFailure = Objects.requireNonNull(structuredFailure, "structuredFailure");
      if (rejection == Rejection.NONE && (!reason.isEmpty() || structuredFailure.isPresent())) {
        throw new IllegalArgumentException(
            "accepted outcomes must not have a reason or structured failure");
      }
      if (rejection != Rejection.NONE
          && (reason.isEmpty()
              || structuredFailure.isEmpty()
              || structuredFailure.orElseThrow().code() != rejection)) {
        throw new IllegalArgumentException(
            "rejected outcomes require a reason and a matching structured failure");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    /** Whether all checks selected by the request accepted the transaction. */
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
      byte[] transactionCbor = request.transactionCbor();
      requireExactConwayEnvelope(transactionCbor);
      decoded = ConwayTx.decodeTransaction(transactionCbor);
    } catch (RuntimeException malformed) {
      return rejected(
          new byte[0],
          Rejection.MALFORMED_TRANSACTION,
          "malformed transaction: " + messageOf(malformed),
          Optional.empty());
    }

    int major = enactedProtocolMajor(request.protocolParamsCbor());
    int wireMajor = major;
    Transaction transaction = decoded.body();
    byte[] transactionId = transaction.txId();
    try {
      com.zw3rk.bean.ledger.conway.LeiosPrototype activeGen = activeGeneration();
      wireMajor =
          request.protocolParamsCbor() == null
              ? (activeGen.atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W42)
                  ? 12
                  : major)
              : major;
      ProtocolParams protocolParams = decodeProtocolParams(request.protocolParamsCbor());
      SlotTime slotTime = adapt(request.slotClock, request.validationSlot);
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
          new LedgerValidator(quarantine, protocolParams, request.networkId, slotTime);
      // #204: the withdrawal drain rule needs live account balances. Absent (the default), the
      // validator fails closed on withdrawal-bearing transactions — see Request's convenience ctor.
      validator.setRewardAccounts(adapt(request.rewardAccounts, transaction));
      // Finding 2: a dry run has no decoded Dijkstra body to read the generation from, so — like
      // the mempool and the phase-1 follow monitor — it falls back to the armed one. A caller
      // asking "would the network accept this?" must be told the answer for the network the node
      // is actually on.
      validator.setWithdrawalPrototype(activeGen);
      try {
        request.validationSlot.ifPresent(
            slot -> validator.requireValidityInterval(transaction, slot));
        validator.applyTransaction(transaction, decoded.witnessSet());
      } catch (ValidationException phaseOne) {
        return rejected(
            transactionId,
            ordinaryInputsResolved || isInputIndependent(phaseOne)
                ? Rejection.PHASE_ONE
                : Rejection.UNRESOLVED_INPUT,
            messageOf(phaseOne),
            phaseOne.structuredError(),
            wireMajor);
      }

      if (request.mode == ValidationMode.PHASE_ONE) {
        // CN11: PHASE_ONE builds no script-purpose plan, so the disjoint-inputs rule (pv 9-10
        // BabbageNonDisjointRefInputs) was never judged here. Count a disagreement always; refuse
        // only behind the default-off un-raised gate (the PHASE_ONE_AND_SCRIPTS path reaches the
        // same rule, and the same count, through Phase2Validator -> ScriptPurposePlan).
        if (ScriptPurposePlan.enforcementConfigured()) {
          try {
            ScriptPurposePlan.requireDisjointInputsFor(transaction, major);
          } catch (ValidationException disjoint) {
            return rejected(
                transactionId,
                Rejection.PHASE_ONE,
                messageOf(disjoint),
                disjoint.structuredError(),
                wireMajor);
          }
        } else {
          ScriptPurposePlan.countDisjointDisagreement(transaction, major);
        }
      }
      if (request.mode == ValidationMode.PHASE_ONE_AND_SCRIPTS) {
        Phase2Validator.Result phaseTwo;
        try {
          phaseTwo =
              Phase2Validator.evaluateScripts(
                  transaction, decoded.witnessSet(), protocolParams, preSpend, slotTime, major);
        } catch (ValidationException phaseOne) {
          // With the script-purpose plan enforced, evaluateScripts raises a phase-1 verdict: the
          // plan's own refusal, or script collection's (X61: a PlutusV1/V2 context in a transaction
          // with a Conway-only body field, CollectErrors [BadTranslation …] on both is_valid arms,
          // cardano-ledger a8202cd7f3 Babbage/Rules/Utxos.hs:143, :206; 1.22.1.0 :181-193,
          // :251-267). Both are phase one, not an internal error. Script collection's is the one
          // left when the plan itself builds; it then carries upstream's structured error.
          Optional<ConwayApplyTxErr> structured =
              phaseOne
                  .structuredError()
                  .or(
                      () ->
                          planBuilds(transaction, decoded.witnessSet(), preSpend, major)
                              ? HardForkApplyTxErrCodec.conwayContextError(
                                  phaseOne, transaction, decoded.rawBody())
                              : Optional.empty());
          return rejected(
              transactionId, Rejection.PHASE_ONE, messageOf(phaseOne), structured, wireMajor);
        }
        if (!phaseTwo.planValid()) {
          String details =
              phaseTwo.errors().isEmpty()
                  ? "redeemer(s) " + phaseTwo.failedRedeemers()
                  : String.join("; ", phaseTwo.errors());
          return rejected(transactionId, Rejection.PHASE_ONE, details, Optional.empty(), wireMajor);
        }
        if (!phaseTwo.valid()) {
          String details =
              phaseTwo.errors().isEmpty()
                  ? "redeemer(s) " + phaseTwo.failedRedeemers()
                  : String.join("; ", phaseTwo.errors());
          return rejected(
              transactionId,
              Rejection.PHASE_TWO,
              "phase-2 script failure: " + details,
              Optional.empty(),
              wireMajor);
        }
      }
      return accepted(transactionId);
    } catch (RuntimeException internal) {
      return rejected(
          transactionId,
          Rejection.INTERNAL_ERROR,
          "internal validation error: " + messageOf(internal),
          Optional.empty(),
          wireMajor);
    }
  }

  /** Whether the script-purpose plan of {@code transaction} builds (no phase-1 refusal of its). */
  private static boolean planBuilds(
      Transaction transaction,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      int protocolMajor) {
    try {
      ScriptPurposePlan.build(transaction, witnessSet, utxo, protocolMajor);
      return true;
    } catch (RuntimeException refused) {
      return false;
    }
  }

  /**
   * ZD138: whether {@code failure} is a verdict on the transaction alone: it reads the body, the
   * validation slot or the parameters, never a spent input's value. Such a failure is permanent, so
   * an unresolved ordinary input (UTxO lag) must not relabel it as the transient {@link
   * Rejection#UNRESOLVED_INPUT}; the contract on {@link Rejection} reserves that for failures the
   * missing input may explain.
   */
  private static boolean isInputIndependent(ValidationException failure) {
    return failure
        .structuredError()
        .map(
            e ->
                e instanceof ConwayApplyTxErr.OutsideValidityInterval
                    || e instanceof ConwayApplyTxErr.WrongNetwork
                    || e instanceof ConwayApplyTxErr.WrongNetworkWithdrawal
                    || e instanceof ConwayApplyTxErr.WrongNetworkInTxBody
                    || e instanceof ConwayApplyTxErr.WrongNetworkPool
                    || e instanceof ConwayApplyTxErr.MaxTxSize
                    || e instanceof ConwayApplyTxErr.InputSetEmpty)
        .orElse(false);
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
      Optional<byte[]> rawOutput =
          Objects.requireNonNull(
              resolver.resolve(new InputRef(input.txId(), input.index())),
              "inputResolver returned null");
      if (rawOutput.isPresent()) {
        byte[] snapshot =
            Objects.requireNonNull(rawOutput.orElseThrow(), "inputResolver returned null bytes")
                .clone();
        requireSingleCborItem(snapshot, "resolved Conway TxOut");
        resolved.put(input, ConwayTx.decodeTxOutEntry(snapshot));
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
    return rejected(
        transactionId, rejection, reason, structuredError, Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
  }

  private static Outcome rejected(
      byte[] transactionId,
      Rejection rejection,
      String reason,
      Optional<ConwayApplyTxErr> structuredError,
      int enactedMajor) {
    Optional<byte[]> wire = encodeStructuredError(structuredError, enactedMajor);
    return new Outcome(
        transactionId, rejection, reason, Optional.of(new StructuredFailure(rejection, wire)));
  }

  private static Optional<byte[]> encodeStructuredError(
      Optional<ConwayApplyTxErr> structuredError, int enactedMajor) {
    if (structuredError.isEmpty()) {
      return Optional.empty();
    }
    try {
      com.zw3rk.bean.ledger.conway.LeiosPrototype activeGen = activeGeneration();
      // The else arm is the pre-W42 envelope. encode() branches only on atLeast(W42), so a
      // NONE value here is byte-identical to the previous pre-W42 constant.
      com.zw3rk.bean.ledger.conway.LeiosPrototype generation =
          enactedMajor >= 12
                  && activeGen.atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W42)
              ? activeGen
              : com.zw3rk.bean.ledger.conway.LeiosPrototype.NONE;
      return Optional.of(HardForkApplyTxErrCodec.encode(structuredError.orElseThrow(), generation));
    } catch (RuntimeException unsupportedEncoding) {
      return Optional.empty();
    }
  }

  private static com.zw3rk.bean.ledger.conway.LeiosPrototype activeGeneration() {
    return com.zw3rk.bean.ledger.conway.TxAdmissionSeam.active()
        .generationOverride()
        .orElseGet(com.zw3rk.bean.ledger.conway.LeiosPrototype::active);
  }

  private static ProtocolParams decodeProtocolParams(byte[] protocolParamsCbor) {
    if (protocolParamsCbor == null) {
      return null;
    }
    requireSingleCborItem(protocolParamsCbor, "protocol parameters");
    return SnapshotLoader.protocolParamsFromArray(protocolParamsCbor);
  }

  /**
   * The ENACTED protocol major to cost Plutus scripts under — index 12 of the request's own served
   * pparams array, the same source {@code Enact.applyHardFork} maintains and {@code
   * LedgerValidator.setProtocolMajor} is fed from.
   *
   * <p><b>BEAN-AR2-26.</b> This path used to take {@link Phase2Validator}'s compiled-in PV11
   * constant while the block path took the enacted value, so on any network whose enacted major is
   * not PV11 a dry-run costed V1/V2 scripts under a different cost-model variant than the block
   * apply that follows — the facade would report a budget-marginal transaction valid that bean's
   * own block path then rejects. Deriving it from the caller's pparams needs no new API: the array
   * is already in the request, and it is the authoritative source (deliberately not the block
   * header's SIGNALLED version).
   *
   * <p>Falls back to the constant when no pparams are supplied (the relaxed phase-one path) or when
   * the array is too short to carry index 12, so every unwired caller stays byte-identical.
   */
  private static int enactedProtocolMajor(byte[] protocolParamsCbor) {
    if (protocolParamsCbor == null) {
      return Phase2Validator.DEFAULT_PROTOCOL_MAJOR;
    }
    try {
      return (int) Enact.protocolVersionOf(protocolParamsCbor).major();
    } catch (RuntimeException noProtocolVersionField) {
      return Phase2Validator.DEFAULT_PROTOCOL_MAJOR;
    }
  }

  /**
   * Adapt a facade {@link RewardAccountResolver} into the internal {@link RewardAccountView} by
   * resolving {@code tx}'s distinct reward accounts in <b>one</b> batched call (#204).
   *
   * <p>The batch is taken here, once, before any rule runs, and the resulting snapshot answers
   * every lookup for this dry-run. That is what makes a multi-withdrawal transaction's verdict
   * describe a single ledger instant; calling back per withdrawal would let the state move
   * mid-transaction. Returns {@code null} when no resolver was supplied, which leaves the validator
   * failing closed on withdrawal-bearing transactions.
   */
  private static RewardAccountView adapt(RewardAccountResolver resolver, Transaction tx) {
    if (resolver == null) {
      return null;
    }
    // Our private copies. The resolver never sees these arrays — it gets its own deep clones — so
    // nothing it does to what it was handed can change the account → credential mapping derived
    // from them below. {@code List.copyOf} would not be enough: it copies the list, not the arrays.
    List<byte[]> accounts = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (Transaction.Withdrawal withdrawal : tx.withdrawalEntries()) {
      byte[] account = withdrawal.rewardAccount();
      if (seen.add(HexFormat.of().formatHex(account))) {
        accounts.add(account.clone());
      }
    }
    List<byte[]> handedToResolver = new ArrayList<>(accounts.size());
    for (byte[] account : accounts) {
      handedToResolver.add(account.clone());
    }
    List<OptionalLong> balances =
        accounts.isEmpty() ? List.of() : resolver.resolve(List.copyOf(handedToResolver));
    if (balances == null || balances.size() != accounts.size()) {
      throw new IllegalArgumentException(
          "RewardAccountResolver must return exactly one balance per account: asked for "
              + accounts.size()
              + ", got "
              + (balances == null ? "null" : balances.size()));
    }
    Set<Credential> queried = new java.util.LinkedHashSet<>();
    Map<Credential, Long> registered = new HashMap<>();
    Map<Credential, OptionalLong> answeredFor = new HashMap<>();
    for (int i = 0; i < accounts.size(); i++) {
      OptionalLong balance = balances.get(i);
      if (balance == null) {
        // A null is not "unregistered" — that is OptionalLong.empty(). Guessing which one was meant
        // would turn a resolver bug into a silent missing-account or incomplete-withdrawal verdict.
        throw new IllegalArgumentException(
            "RewardAccountResolver returned a null balance at index "
                + i
                + "; use OptionalLong.empty() for an unregistered account");
      }
      Credential credential = Addresses.rewardAccountCredential(accounts.get(i));
      if (credential == null) {
        continue; // malformed reward account: the rule reports it, there is nothing to resolve
      }
      // Distinct reward addresses can share one staking credential — the mainnet and testnet forms
      // of the same key hash differ only in the header byte. They therefore name the SAME account,
      // and two different balances for it is a contradiction, not something to resolve by picking.
      OptionalLong previous = answeredFor.putIfAbsent(credential, balance);
      if (previous != null && !previous.equals(balance)) {
        throw new IllegalArgumentException(
            "RewardAccountResolver gave conflicting balances for two reward addresses sharing one"
                + " staking credential: "
                + previous
                + " vs "
                + balance);
      }
      queried.add(credential);
      if (balance.isPresent()) {
        registered.put(credential, balance.getAsLong());
      }
    }
    RewardAccountView.Accounts snapshot = new RewardAccountView.Accounts(queried, registered, 0L);
    return new RewardAccountView() {
      @Override
      public RewardAccountView.Accounts lookup(java.util.Collection<Credential> credentials) {
        return snapshot; // already the whole union for this transaction — see the class note
      }

      @Override
      public long accountsVersion() {
        return 0L; // a dry-run is a single point-in-time question; there is no pass to invalidate
      }
    };
  }

  private static SlotTime adapt(SlotClock clock, OptionalLong validationSlot) {
    if (clock == null) {
      return null;
    }
    ForecastHorizon.EraParams eraParams = knownEraParams(clock);
    ForecastHorizon horizon =
        eraParams != null && validationSlot != null && validationSlot.isPresent()
            ? ForecastHorizon.forMempool(eraParams, validationSlot)
            : null;
    return new SlotTime(
        clock.systemStartMilliseconds(),
        clock.shelleyFirstSlot(),
        clock.byronSlotMilliseconds(),
        clock.shelleySlotMilliseconds(),
        horizon,
        eraParams);
  }

  private static ForecastHorizon.EraParams knownEraParams(SlotClock clock) {
    if (clock.byronSlotMilliseconds() == SlotTime.BYRON_SLOT_MS
        && clock.shelleySlotMilliseconds() == SlotTime.SHELLEY_SLOT_MS) {
      if (clock.systemStartMilliseconds() == 1_506_203_091_000L
          && clock.shelleyFirstSlot() == 4_492_800L) {
        return ForecastHorizon.EraParams.MAINNET;
      }
      if (clock.systemStartMilliseconds() == 1_654_041_600_000L
          && clock.shelleyFirstSlot() == 86_400L) {
        return ForecastHorizon.EraParams.PREPROD;
      }
      if (clock.systemStartMilliseconds() == 1_666_656_000_000L && clock.shelleyFirstSlot() == 0L) {
        return ForecastHorizon.EraParams.PREVIEW;
      }
      if (clock.systemStartMilliseconds() == 1_792_281_600_000L && clock.shelleyFirstSlot() == 0L) {
        return ForecastHorizon.EraParams.LEIOS;
      }
    }
    return null;
  }

  private static void requireExactConwayEnvelope(byte[] transactionCbor) {
    StrictCborReader reader = new StrictCborReader(MemorySegment.ofArray(transactionCbor));
    reader.readArrayHeaderExact(4);
    for (int i = 0; i < 4; i++) {
      reader.skipValue();
    }
    reader.requireFullyConsumed();
  }

  private static void requireSingleCborItem(byte[] cbor, String description) {
    try {
      StrictCborReader reader = new StrictCborReader(MemorySegment.ofArray(cbor));
      reader.skipValue();
      reader.requireFullyConsumed();
    } catch (RuntimeException malformed) {
      throw new IllegalArgumentException(
          description + " must be exactly one complete CBOR item: " + messageOf(malformed),
          malformed);
    }
  }

  private static String messageOf(RuntimeException failure) {
    String message = failure.getMessage();
    return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
  }
}
