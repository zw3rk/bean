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

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Era-neutral seam through which {@link Mempool} admits transactions whose wire body or witness set
 * carries Dijkstra-era novelty (such as a {@code sub_transactions} hierarchy under body key 23, a
 * {@code guards} credential or guarding redeemer under tag 6, or a {@code PlutusV4} witness script
 * under key 8) without coupling {@code ledger-conway} to {@code ledger-dijkstra}.
 *
 * <p>Modelled after {@link TxLevelProjection}: {@link #CONWAY} is the inert default (claims
 * nothing, leaving Conway, W35, and W36 mempool admission byte-for-byte unchanged), while {@code
 * DijkstraTxAdmission} in {@code ledger-dijkstra} claims and judges W41 transactions with {@code
 * DijkstraLedgerValidator} (phase 1) and {@code DijkstraPhase2} (phase 2) against the mempool's
 * working UTxO, as the block path does.
 */
public interface TxAdmissionSeam {

  /** Outcome of a seam-judged phase-1 validation pass. */
  record Phase1Outcome(
      boolean valid, String reason, ConwayApplyTxErr structured, ValidationException exception) {

    public static Phase1Outcome ok() {
      return new Phase1Outcome(true, null, null, null);
    }

    public static Phase1Outcome rejected(ValidationException error) {
      Objects.requireNonNull(error, "error");
      return new Phase1Outcome(
          false, error.getMessage(), error.structuredError().orElse(null), error);
    }

    public static Phase1Outcome rejected(String reason, ConwayApplyTxErr structured) {
      return new Phase1Outcome(false, Objects.requireNonNull(reason, "reason"), structured, null);
    }
  }

  /** Outcome of a seam-judged phase-2 script evaluation pass. */
  record Phase2Outcome(boolean valid, String reason, ConwayApplyTxErr structured) {

    public static Phase2Outcome ok() {
      return new Phase2Outcome(true, null, null);
    }

    public static Phase2Outcome rejected(String reason, ConwayApplyTxErr structured) {
      return new Phase2Outcome(false, Objects.requireNonNull(reason, "reason"), structured);
    }
  }

  /**
   * The Leios prototype generation this seam judges under, or {@link Optional#empty()} for the
   * Conway default.
   */
  default Optional<LeiosPrototype> generationOverride() {
    return Optional.empty();
  }

  /**
   * Whether this seam claims a transaction with the given raw body and raw witness-set CBOR bytes.
   */
  boolean claims(byte[] rawBody, byte[] rawWitnessSet);

  /** Whether this seam claims the given decoded mempool transaction. */
  default boolean claims(Mempool.Tx tx) {
    return tx != null && claims(tx.rawBody(), tx.rawWitnessSet());
  }

  /** Record in the per-thread decode cache that {@code tx} was not claimed by this seam. */
  default void noteUnclaimed(Mempool.Tx tx) {}

  /**
   * Decode {@code standaloneTxCbor} when claimed by this seam under the active generation, or
   * return {@link Optional#empty()} so {@link Mempool.Tx#decode} falls back to the ordinary Conway
   * decoder.
   */
  Optional<Mempool.Tx> decode(byte[] standaloneTxCbor, int protocolMajor);

  /** Compute the withdrawal rule for a claimed transaction against {@code working}. */
  default LedgerValidator.WithdrawalRule withdrawalRuleFor(
      Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    return tx != null ? tx.withdrawalRule() : LedgerValidator.WithdrawalRule.EXACT_DRAIN;
  }

  /**
   * Whether {@code tx} carries or uses any Plutus script requiring phase-2 evaluation against
   * {@code working}.
   */
  default boolean hasPlutus(Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    return false;
  }

  /**
   * Whether {@link #evaluatePhase2} judges {@code tx}'s scripts: every transaction this seam
   * {@link #claims}, and, for an era seam, also a Conway-shaped one that can run a script only the
   * era evaluates (a PlutusV4 reference script, {@link
   * Phase2Validator#hasPlutusV4ReferenceScript}). The Conway default judges nothing.
   */
  default boolean judgesPhase2(Mempool.Tx tx, Map<Transaction.Input, UtxoEntry> working) {
    return claims(tx);
  }

  /** Evaluate phase-2 scripts for a claimed transaction against {@code working}. */
  default Phase2Outcome evaluatePhase2(
      Mempool.Tx tx,
      ProtocolParams pparams,
      Map<Transaction.Input, UtxoEntry> working,
      SlotTime slotTime,
      int protocolMajor) {
    return Phase2Outcome.ok();
  }

  /**
   * Additional mempool phase-1 admission context (L-PRET, ISVALID-GAPS, registration rules, and
   * L-SDH enforcement) forwarded to the era admission seam so the seam's {@code
   * DijkstraLedgerValidator} runs the single canonical implementation of those rules.
   *
   * <p>{@code admissionExpirySlot} (NDC-B6) is the slot {@code VotingOnExpiredGovAction} is judged
   * at: the mempool's {@code succ tip} (the forging slot itself in a forge snapshot), not the
   * validity-interval {@code slot} that {@code validatePhase1} receives (max of tip and wall
   * clock). Negative means no tip is known and expiry is unjudged; {@link #UNSET_EXPIRY_SLOT} means
   * the caller did not supply one and the seam falls back to {@code slot}.
   */
  record Phase1Context(
      java.util.function.LongUnaryOperator epochOfSlot,
      LedgerValidator.TreasuryView treasury,
      LedgerValidator.DRepDelegationView drepDelegations,
      LedgerValidator.DRepDelegatorIndex drepDelegatorIndex,
      CertState.DRepRegistrations drepRegistrations,
      LedgerValidator.HardForkBase hardForkBase,
      boolean enforceRegistrationRules,
      boolean scriptIntegrityEnforce,
      LedgerValidator.EnactedGovView enactedGovView,
      long admissionExpirySlot) {

    /** No expiry slot supplied: the seam judges expiry at the validity-interval slot. */
    public static final long UNSET_EXPIRY_SLOT = Long.MIN_VALUE;

    public static final Phase1Context EMPTY =
        new Phase1Context(
            null, null, null, null, null, null, false, false, null, UNSET_EXPIRY_SLOT);

    /** The slot to judge vote expiry at, given the validity-interval {@code slot}. */
    public long expirySlotOr(long slot) {
      return admissionExpirySlot == UNSET_EXPIRY_SLOT ? slot : admissionExpirySlot;
    }
  }

  /** Validate phase-1 ledger rules for a claimed transaction against {@code working}. */
  default Phase1Outcome validatePhase1(
      Mempool.Tx tx,
      Map<Transaction.Input, UtxoEntry> working,
      ProtocolParams pparams,
      int networkId,
      long slot,
      RewardAccountView rewardAccounts,
      RewardAccountView.Overlay accountsPass,
      CertState certStatePass,
      boolean certStateRequired,
      GovState govStatePass,
      boolean govStateRequired,
      LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
      LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
      boolean phase2Valid) {
    return Phase1Outcome.ok();
  }

  /**
   * Validate phase-1 ledger rules for a claimed transaction against {@code working}, including the
   * mempool's {@link Phase1Context}.
   */
  default Phase1Outcome validatePhase1(
      Mempool.Tx tx,
      Map<Transaction.Input, UtxoEntry> working,
      ProtocolParams pparams,
      int networkId,
      long slot,
      RewardAccountView rewardAccounts,
      RewardAccountView.Overlay accountsPass,
      CertState certStatePass,
      boolean certStateRequired,
      GovState govStatePass,
      boolean govStateRequired,
      LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource,
      LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource,
      boolean phase2Valid,
      Phase1Context context) {
    return validatePhase1(
        tx,
        working,
        pparams,
        networkId,
        slot,
        rewardAccounts,
        accountsPass,
        certStatePass,
        certStateRequired,
        govStatePass,
        govStateRequired,
        poolVrfKeyHashSource,
        poolBlsKeyHashSource,
        phase2Valid);
  }

  /** Clear any per-thread decode cache retained during a single admission attempt. */
  default void clearDecodeCache() {}

  /**
   * Return the script hashes required by {@code tx} against {@code utxo}, delegating to the
   * package-private {@link WitnessValidator#neededScriptHashes(Transaction, java.util.List, Map)}.
   */
  static java.util.Set<String> neededScriptHashes(
      Transaction tx, Map<Transaction.Input, UtxoEntry> utxo) {
    return WitnessValidator.neededScriptHashes(tx, tx.inputs(), utxo);
  }

  /**
   * Check {@code current_treasury_value} on {@code tx} via the package-private {@link
   * LedgerValidator#recheckTreasuryValue(Transaction)}.
   */
  static void requireTreasuryValue(LedgerValidator validator, Transaction tx) {
    validator.recheckTreasuryValue(tx);
  }

  /** Inert Conway default: claims nothing and leaves Conway mempool admission unchanged. */
  TxAdmissionSeam CONWAY =
      new TxAdmissionSeam() {
        @Override
        public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
          return false;
        }

        @Override
        public Optional<Mempool.Tx> decode(byte[] standaloneTxCbor, int protocolMajor) {
          return Optional.empty();
        }
      };

  /** Install the process-wide mempool admission seam override. */
  static void arm(TxAdmissionSeam seam) {
    Holder.active = Objects.requireNonNull(seam, "seam");
  }

  /**
   * Return the active admission seam: an explicitly armed override if set, otherwise the seam
   * exposed by {@link TxLevelProjection#active()}.
   */
  static TxAdmissionSeam active() {
    TxAdmissionSeam explicit = Holder.active;
    return explicit != null ? explicit : TxLevelProjection.active().admissionSeam();
  }

  /** Reset the explicit override for test isolation. */
  static void resetForTesting() {
    Holder.active = null;
  }
}

final class Holder {
  static volatile TxAdmissionSeam active;

  private Holder() {}
}
