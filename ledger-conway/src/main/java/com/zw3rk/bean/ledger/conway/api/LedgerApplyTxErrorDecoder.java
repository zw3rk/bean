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
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Decodes a node's Conway transaction rejection into an immutable, owner-neutral public model.
 *
 * <p>The wire hierarchy and codec are provider implementation details. Every array is copied both
 * into and out of this API, every collection is immutable, and transaction references and values
 * use the supported ledger projection types.
 */
public final class LedgerApplyTxErrorDecoder {

  private LedgerApplyTxErrorDecoder() {}

  /**
   * Decode the first structured predicate failure in a HardFork {@code ApplyTxErr}.
   *
   * @param hardForkApplyTxErrCbor exact rejection bytes returned by LocalTxSubmission
   * @return the copied failure, or empty when the wire shape is malformed or unsupported
   */
  public static Optional<Failure> decodeFirst(byte[] hardForkApplyTxErrCbor) {
    byte[] snapshot =
        Objects.requireNonNull(hardForkApplyTxErrCbor, "hardForkApplyTxErrCbor").clone();
    // The generation-parameterized overload gates tag 7's sizes and tag 8; the default reads W42
    // and would drop W49 failures, so judge under the armed process generation (NONE on a
    // non-Leios node, exactly the old default there).
    return HardForkApplyTxErrCodec.decodeFirst(
            snapshot, com.zw3rk.bean.ledger.conway.LeiosPrototype.active())
        .map(LedgerApplyTxErrorDecoder::project);
  }

  /** A copied structured Conway transaction rejection. */
  public sealed interface Failure {}

  public record BadInputsUtxo(List<LedgerTransactionProjection.Input> inputs) implements Failure {
    public BadInputsUtxo {
      inputs = List.copyOf(inputs);
    }
  }

  public record FeeTooSmall(long minFee, long suppliedFee) implements Failure {}

  public record InputSetEmpty() implements Failure {}

  public record MaxTxSize(long measured, long max) implements Failure {}

  public record InvalidMetadata() implements Failure {}

  public record MissingScripts(List<byte[]> scriptHashes) implements Failure {
    public MissingScripts {
      scriptHashes = copyBytes(scriptHashes);
    }

    @Override
    public List<byte[]> scriptHashes() {
      return copyBytes(scriptHashes);
    }
  }

  public record FailingNativeScripts(List<byte[]> scriptHashes) implements Failure {
    public FailingNativeScripts {
      scriptHashes = copyBytes(scriptHashes);
    }

    @Override
    public List<byte[]> scriptHashes() {
      return copyBytes(scriptHashes);
    }
  }

  public record ExtraneousScripts(List<byte[]> scriptHashes) implements Failure {
    public ExtraneousScripts {
      scriptHashes = copyBytes(scriptHashes);
    }

    @Override
    public List<byte[]> scriptHashes() {
      return copyBytes(scriptHashes);
    }
  }

  public record MalformedScripts(List<byte[]> scriptHashes) implements Failure {
    public MalformedScripts {
      scriptHashes = copyBytes(scriptHashes);
    }

    @Override
    public List<byte[]> scriptHashes() {
      return copyBytes(scriptHashes);
    }
  }

  /** UTXOW Sum 17, {@code MalformedReferenceScripts}: output / collateral-return scriptRefs. */
  public record MalformedReferenceScripts(List<byte[]> scriptHashes) implements Failure {
    public MalformedReferenceScripts {
      scriptHashes = copyBytes(scriptHashes);
    }

    @Override
    public List<byte[]> scriptHashes() {
      return copyBytes(scriptHashes);
    }
  }

  public record MissingMetadataHash(byte[] auxDataHash) implements Failure {
    public MissingMetadataHash {
      auxDataHash = copy(auxDataHash);
    }

    @Override
    public byte[] auxDataHash() {
      return copy(auxDataHash);
    }
  }

  public record MissingMetadata(byte[] auxDataHash) implements Failure {
    public MissingMetadata {
      auxDataHash = copy(auxDataHash);
    }

    @Override
    public byte[] auxDataHash() {
      return copy(auxDataHash);
    }
  }

  public record MissingSignatories(List<byte[]> keyHashes) implements Failure {
    public MissingSignatories {
      keyHashes = copyBytes(keyHashes);
    }

    @Override
    public List<byte[]> keyHashes() {
      return copyBytes(keyHashes);
    }
  }

  public record NoCollateralInputs() implements Failure {}

  public record InvalidWitnesses(List<byte[]> vkeys) implements Failure {
    public InvalidWitnesses {
      vkeys = copyBytes(vkeys);
    }

    @Override
    public List<byte[]> vkeys() {
      return copyBytes(vkeys);
    }
  }

  public record OutsideValidityInterval(
      OptionalLong invalidBefore, OptionalLong invalidHereafter, long currentSlot)
      implements Failure {
    public OutsideValidityInterval {
      Objects.requireNonNull(invalidBefore, "invalidBefore");
      Objects.requireNonNull(invalidHereafter, "invalidHereafter");
    }
  }

  public record ConflictingMetadataHash(byte[] provided, byte[] computed) implements Failure {
    public ConflictingMetadataHash {
      provided = copy(provided);
      computed = copy(computed);
    }

    @Override
    public byte[] provided() {
      return copy(provided);
    }

    @Override
    public byte[] computed() {
      return copy(computed);
    }
  }

  public record InsufficientCollateral(long balanceComputed, long required) implements Failure {}

  public record IncorrectTotalCollateral(long collateralProvided, long declared)
      implements Failure {}

  public record OutsideForecast(long slot) implements Failure {}

  public record ValueNotConserved(
      LedgerTransactionProjection.Value consumed, LedgerTransactionProjection.Value produced)
      implements Failure {
    public ValueNotConserved {
      Objects.requireNonNull(consumed, "consumed");
      Objects.requireNonNull(produced, "produced");
    }
  }

  public record NonAdaCollateral(LedgerTransactionProjection.Value collateral) implements Failure {
    public NonAdaCollateral {
      Objects.requireNonNull(collateral, "collateral");
    }
  }

  public record ExecutionUnitsTooLarge(
      long providedMem, long providedSteps, long maxMem, long maxSteps) implements Failure {}

  public record WrongNetwork(int network, List<byte[]> addresses) implements Failure {
    public WrongNetwork {
      addresses = copyBytes(addresses);
    }

    @Override
    public List<byte[]> addresses() {
      return copyBytes(addresses);
    }
  }

  /** UTXO Sum 8 (Conway only): every withdrawal account on a network other than {@code network}. */
  public record WrongNetworkWithdrawal(int network, List<byte[]> rewardAccounts)
      implements Failure {
    public WrongNetworkWithdrawal {
      rewardAccounts = copyBytes(rewardAccounts);
    }

    @Override
    public List<byte[]> rewardAccounts() {
      return copyBytes(rewardAccounts);
    }
  }

  /** UTXO Sum 16 (Dijkstra Sum 15): the body's network id is not the node's. */
  public record WrongNetworkInTxBody(int expected, int supplied) implements Failure {}

  /** GOV Sum 16: a proposal's deposit-return account is not registered. */
  public record ProposalReturnAccountDoesNotExist(byte[] rewardAccount) implements Failure {
    public ProposalReturnAccountDoesNotExist {
      rewardAccount = copy(rewardAccount);
    }

    @Override
    public byte[] rewardAccount() {
      return copy(rewardAccount);
    }
  }

  public record GovernanceProposalDepositMismatch(long provided, long required)
      implements Failure {}

  public record OutputTooBig(List<LedgerApplyTxErrorProjection.Output> outputs) implements Failure {
    public OutputTooBig {
      outputs = List.copyOf(outputs);
    }
  }

  public record BabbageOutputTooSmall(List<Entry> entries) implements Failure {
    public BabbageOutputTooSmall {
      entries = List.copyOf(entries);
    }

    public record Entry(LedgerApplyTxErrorProjection.Output output, long minimumRequired) {
      public Entry {
        Objects.requireNonNull(output, "output");
      }
    }
  }

  public record BabbageNonDisjointRefInputs(List<LedgerTransactionProjection.Input> inputs)
      implements Failure {
    public BabbageNonDisjointRefInputs {
      inputs = List.copyOf(inputs);
    }
  }

  /** A withdrawal naming a reward account that is not registered (#204). */
  public record WithdrawalsMissingAccounts(List<Entry> withdrawals) implements Failure {
    public WithdrawalsMissingAccounts {
      withdrawals = List.copyOf(withdrawals);
    }

    /** The reward account and the coin the transaction declared for it. */
    public record Entry(byte[] rewardAccount, long declared) {
      public Entry {
        rewardAccount = rewardAccount.clone();
      }

      @Override
      public byte[] rewardAccount() {
        return rewardAccount.clone();
      }
    }
  }

  /** A withdrawal that does not drain its reward account exactly (#204). */
  public record IncompleteWithdrawals(List<Mismatch> withdrawals) implements Failure {
    public IncompleteWithdrawals {
      withdrawals = List.copyOf(withdrawals);
    }

    /** {@code supplied} is the declared withdrawal, {@code expected} the account's balance. */
    public record Mismatch(byte[] rewardAccount, long supplied, long expected) {
      public Mismatch {
        rewardAccount = rewardAccount.clone();
      }

      @Override
      public byte[] rewardAccount() {
        return rewardAccount.clone();
      }
    }
  }

  /**
   * A withdrawal that declares more than its reward account holds — the Dijkstra {@code
   * prototype-2026w36} non-legacy verdict ({@code Rules/Entities.hs:114}). {@code supplied} is the
   * declared withdrawal, {@code expected} the account's balance, as for {@link
   * IncompleteWithdrawals}.
   */
  public record ExceededBalancesInWithdrawals(List<IncompleteWithdrawals.Mismatch> withdrawals)
      implements Failure {
    public ExceededBalancesInWithdrawals {
      withdrawals = List.copyOf(withdrawals);
    }
  }

  public record WithdrawalsNotDelegatedToDRep(List<byte[]> stakeKeyHashes) implements Failure {
    public WithdrawalsNotDelegatedToDRep {
      stakeKeyHashes = copyBytes(stakeKeyHashes);
    }

    @Override
    public List<byte[]> stakeKeyHashes() {
      return copyBytes(stakeKeyHashes);
    }
  }

  public record ConflictingCommitteeUpdate(List<Cred> members) implements Failure {
    public ConflictingCommitteeUpdate {
      members = List.copyOf(members);
    }
  }

  public record Cred(int kind, byte[] hash) {
    public Cred {
      hash = copy(hash);
    }

    @Override
    public byte[] hash() {
      return copy(hash);
    }
  }

  public record DRepAlreadyRegistered(Cred drep) implements Failure {
    public DRepAlreadyRegistered {
      Objects.requireNonNull(drep, "drep");
    }
  }

  public record DRepNotRegistered(Cred drep) implements Failure {
    public DRepNotRegistered {
      Objects.requireNonNull(drep, "drep");
    }
  }

  public record UnknownCommitteeMember(Cred member) implements Failure {
    public UnknownCommitteeMember {
      Objects.requireNonNull(member, "member");
    }
  }

  public record CommitteeHasPreviouslyResigned(Cred member) implements Failure {
    public CommitteeHasPreviouslyResigned {
      Objects.requireNonNull(member, "member");
    }
  }

  public record GovActionsDoNotExist(List<LedgerTransactionProjection.Input> govActions)
      implements Failure {
    public GovActionsDoNotExist {
      govActions = List.copyOf(govActions);
    }
  }

  public record DRepIncorrectDeposit(long provided, long expected) implements Failure {}

  /** GOVCERT Sum 4, {@code ConwayDRepIncorrectRefund} (CN87). */
  public record DRepIncorrectRefund(long provided, long expected) implements Failure {}

  /** DELEG Sum 1, {@code IncorrectDepositDELEG} (the pre-protocol-11 deposit/refund form). */
  public record DelegIncorrectDeposit(long deposit) implements Failure {}

  /** DELEG Sum 8, {@code RefundIncorrectDELEG} (protocol 11+). */
  public record DelegRefundMismatch(long provided, long expected) implements Failure {}

  /** GOV Sum 1, {@code MalformedProposal}: the offending parameter-change action's parts. */
  public record MalformedProposal(
      java.util.Optional<LedgerTransactionProjection.Input> prevAction,
      byte[] protocolParamUpdate,
      java.util.Optional<byte[]> guardrailScriptHash)
      implements Failure {
    public MalformedProposal {
      protocolParamUpdate = copy(protocolParamUpdate);
      guardrailScriptHash = guardrailScriptHash.map(byte[]::clone);
    }

    @Override
    public byte[] protocolParamUpdate() {
      return copy(protocolParamUpdate);
    }

    @Override
    public java.util.Optional<byte[]> guardrailScriptHash() {
      return guardrailScriptHash.map(byte[]::clone);
    }
  }

  /** GOV Sum 7, {@code ExpirationEpochTooSmall}: the offending members and their epochs. */
  public record ExpirationEpochTooSmall(List<Member> members) implements Failure {
    public ExpirationEpochTooSmall {
      members = List.copyOf(members);
    }

    public record Member(Cred credential, long epoch) {
      public Member {
        Objects.requireNonNull(credential, "credential");
      }
    }
  }

  /** GOV Sum 13, {@code DisallowedVotesDuringBootstrap}. */
  public record DisallowedVotesDuringBootstrap(List<VoterVote> votes) implements Failure {
    public DisallowedVotesDuringBootstrap {
      votes = List.copyOf(votes);
    }
  }

  /** UTXOW Sum 14, {@code UnspendableUTxONoDatumHash}. */
  public record UnspendableUtxoNoDatumHash(List<LedgerTransactionProjection.Input> inputs)
      implements Failure {
    public UnspendableUtxoNoDatumHash {
      inputs = List.copyOf(inputs);
    }
  }

  public record Voter(int tag, byte[] hash) {
    public Voter {
      hash = copy(hash);
    }

    @Override
    public byte[] hash() {
      return copy(hash);
    }
  }

  public record VotersDoNotExist(List<Voter> voters) implements Failure {
    public VotersDoNotExist {
      voters = List.copyOf(voters);
    }
  }

  /** GOV Sum 18 {@code UnelectedCommitteeVoters}: committee hot credentials, in wire order. */
  public record UnelectedCommitteeVoters(List<Cred> hotCredentials) implements Failure {
    public UnelectedCommitteeVoters {
      hotCredentials = List.copyOf(hotCredentials);
    }
  }

  /**
   * LEDGER Sum 7 {@code ConwayMempoolFailure}: a refusal of the MEMPOOL rule, with upstream's text.
   */
  public record MempoolFailure(String text) implements Failure {
    public MempoolFailure {
      Objects.requireNonNull(text, "text");
    }
  }

  public record VoterVote(Voter voter, LedgerTransactionProjection.Input proposal) {
    public VoterVote {
      Objects.requireNonNull(voter, "voter");
      Objects.requireNonNull(proposal, "proposal");
    }
  }

  public record DisallowedVoters(List<VoterVote> votes) implements Failure {
    public DisallowedVoters {
      votes = List.copyOf(votes);
    }
  }

  public record VotingOnExpiredActions(List<VoterVote> votes) implements Failure {
    public VotingOnExpiredActions {
      votes = List.copyOf(votes);
    }
  }

  public record RefScriptsSizeTooBig(long measured, long max) implements Failure {}

  public record StakeKeyAlreadyRegistered(Cred cred) implements Failure {
    public StakeKeyAlreadyRegistered {
      Objects.requireNonNull(cred, "cred");
    }
  }

  public record StakeKeyNotRegistered(Cred cred) implements Failure {
    public StakeKeyNotRegistered {
      Objects.requireNonNull(cred, "cred");
    }
  }

  public record StakeKeyNonZeroBalance(long balance) implements Failure {}

  public record DelegateeStakePoolNotRegistered(byte[] poolKeyHash) implements Failure {
    public DelegateeStakePoolNotRegistered {
      poolKeyHash = copy(poolKeyHash);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }
  }

  public record DelegDepositMismatch(long provided, long expected) implements Failure {}

  public record PoolNotRegistered(byte[] poolKeyHash) implements Failure {
    public PoolNotRegistered {
      poolKeyHash = copy(poolKeyHash);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }
  }

  public record StakePoolCostTooLow(long declared, long minimum) implements Failure {}

  public record StakePoolRetirementWrongEpoch(
      long currentEpoch, long declaredEpoch, long firstInvalidEpoch) implements Failure {}

  public record PoolMetadataHashTooBig(byte[] poolKeyHash, long computedSize) implements Failure {
    public PoolMetadataHashTooBig {
      poolKeyHash = copy(poolKeyHash);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }
  }

  public record DelegateeDRepNotRegistered(Cred drep) implements Failure {
    public DelegateeDRepNotRegistered {
      Objects.requireNonNull(drep, "drep");
    }
  }

  public record WrongNetworkPool(long expectedNetId, long suppliedNetId, byte[] poolKeyHash)
      implements Failure {
    public WrongNetworkPool {
      poolKeyHash = copy(poolKeyHash);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }
  }

  public record ProposalNetworkMismatch(byte[] rewardAccount, long expectedNetwork)
      implements Failure {
    public ProposalNetworkMismatch {
      rewardAccount = copy(rewardAccount);
    }

    @Override
    public byte[] rewardAccount() {
      return copy(rewardAccount);
    }
  }

  public record TreasuryWithdrawalNetworkMismatch(List<byte[]> rewardAccounts, long expectedNetwork)
      implements Failure {
    public TreasuryWithdrawalNetworkMismatch {
      rewardAccounts = copyBytes(rewardAccounts);
    }

    @Override
    public List<byte[]> rewardAccounts() {
      return copyBytes(rewardAccounts);
    }
  }

  public record ZeroTreasuryWithdrawals() implements Failure {}

  /**
   * GOV Sum 17: the treasury-withdrawal accounts that are not registered after CERTS, in upstream's
   * {@code Map.keys} order.
   */
  public record TreasuryWithdrawalReturnAccountsDoNotExist(List<byte[]> rewardAccounts)
      implements Failure {
    public TreasuryWithdrawalReturnAccountsDoNotExist {
      rewardAccounts = copyBytes(rewardAccounts);
    }

    @Override
    public List<byte[]> rewardAccounts() {
      return copyBytes(rewardAccounts);
    }
  }

  public record DisallowedProposalDuringBootstrap() implements Failure {}

  public record TreasuryValueMismatch(long computed, long provided) implements Failure {}

  public record MissingRequiredDatums(List<byte[]> missing, List<byte[]> received)
      implements Failure {
    public MissingRequiredDatums {
      missing = copyBytes(missing);
      received = copyBytes(received);
    }

    @Override
    public List<byte[]> missing() {
      return copyBytes(missing);
    }

    @Override
    public List<byte[]> received() {
      return copyBytes(received);
    }
  }

  public record NotAllowedSupplementalDatums(List<byte[]> notAllowed, List<byte[]> allowed)
      implements Failure {
    public NotAllowedSupplementalDatums {
      notAllowed = copyBytes(notAllowed);
      allowed = copyBytes(allowed);
    }

    @Override
    public List<byte[]> notAllowed() {
      return copyBytes(notAllowed);
    }

    @Override
    public List<byte[]> allowed() {
      return copyBytes(allowed);
    }
  }

  public record StakePoolVrfKeyAlreadyRegistered(byte[] poolKeyHash, byte[] vrfKeyHash)
      implements Failure {
    public StakePoolVrfKeyAlreadyRegistered {
      poolKeyHash = copy(poolKeyHash);
      vrfKeyHash = copy(vrfKeyHash);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }

    @Override
    public byte[] vrfKeyHash() {
      return copy(vrfKeyHash);
    }
  }

  /**
   * rc-2026w41's POOL tag 7: a pool registration whose BLS proof of possession does not verify. It
   * has no Conway encoding; {@link #decodeFirst} produces it from an era-7 (Dijkstra) envelope
   * whose POOL failure is {@code [7, pool, [blsPubKey, possessionProof]]} (HC88).
   */
  public record BlsKeyInvalidProofOfPossession(
      byte[] poolKeyHash, byte[] blsPubKey, byte[] possessionProof) implements Failure {
    public BlsKeyInvalidProofOfPossession {
      poolKeyHash = copy(poolKeyHash);
      blsPubKey = copy(blsPubKey);
      possessionProof = copy(possessionProof);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }

    @Override
    public byte[] blsPubKey() {
      return copy(blsPubKey);
    }

    @Override
    public byte[] possessionProof() {
      return copy(possessionProof);
    }
  }

  /**
   * W49's POOL tag 8: a pool registration reusing a BLS public key another pool already uses. It
   * has no Conway encoding; {@link #decodeFirst} produces it from an era-7 (Dijkstra) envelope
   * whose POOL failure is {@code [8, pool, [blsPubKey, possessionProof]]} (HC88).
   */
  public record BlsKeyAlreadyRegistered(
      byte[] poolKeyHash, byte[] blsPubKey, byte[] possessionProof) implements Failure {
    public BlsKeyAlreadyRegistered {
      poolKeyHash = copy(poolKeyHash);
      blsPubKey = copy(blsPubKey);
      possessionProof = copy(possessionProof);
    }

    @Override
    public byte[] poolKeyHash() {
      return copy(poolKeyHash);
    }

    @Override
    public byte[] blsPubKey() {
      return copy(blsPubKey);
    }

    @Override
    public byte[] possessionProof() {
      return copy(possessionProof);
    }
  }

  public record TooManyCollateralInputs(long maximum, long counted) implements Failure {}

  public record BootstrapAddrAttrsTooBig(List<LedgerApplyTxErrorProjection.Output> outputs)
      implements Failure {
    public BootstrapAddrAttrsTooBig {
      outputs = List.copyOf(outputs);
    }
  }

  public record RedeemerPointer(int purpose, long index) {}

  public record ExtraneousRedeemers(List<RedeemerPointer> pointers) implements Failure {
    public ExtraneousRedeemers {
      pointers = List.copyOf(pointers);
    }
  }

  public record ScriptIntegrityHashMismatch(byte[] provided, byte[] computed) implements Failure {
    public ScriptIntegrityHashMismatch {
      provided = copyNullable(provided);
      computed = copyNullable(computed);
    }

    @Override
    public byte[] provided() {
      return copyNullable(provided);
    }

    @Override
    public byte[] computed() {
      return copyNullable(computed);
    }
  }

  public record ScriptsNotPaidUtxo(List<CollateralEntry> entries) implements Failure {
    public ScriptsNotPaidUtxo {
      entries = List.copyOf(entries);
    }
  }

  public record CollateralEntry(
      LedgerTransactionProjection.Input input, LedgerApplyTxErrorProjection.Output output) {
    public CollateralEntry {
      Objects.requireNonNull(input, "input");
      Objects.requireNonNull(output, "output");
    }
  }

  public record MissingRedeemers(List<SpendRedeemer> redeemers) implements Failure {
    public MissingRedeemers {
      redeemers = List.copyOf(redeemers);
    }
  }

  /**
   * One {@code (PlutusPurpose AsItem, ScriptHash)} entry. A spending entry carries its {@code
   * input} ({@code purposeTag} 0, {@code rawItem} null); every other purpose (1 minting, 2
   * certifying, 3 rewarding, 4 voting, 5 proposing) has a null {@code input} and the item's
   * verbatim CBOR in {@code rawItem} (CN89/CN103).
   */
  public record SpendRedeemer(
      LedgerTransactionProjection.Input input, byte[] scriptHash, int purposeTag, byte[] rawItem) {
    public SpendRedeemer {
      if (rawItem == null) {
        Objects.requireNonNull(input, "input");
      }
      scriptHash = copy(scriptHash);
      rawItem = copyNullable(rawItem);
    }

    /** A spending entry. */
    public SpendRedeemer(LedgerTransactionProjection.Input input, byte[] scriptHash) {
      this(input, scriptHash, 0, null);
    }

    @Override
    public byte[] scriptHash() {
      return copy(scriptHash);
    }

    @Override
    public byte[] rawItem() {
      return copyNullable(rawItem);
    }
  }

  public record InvalidPrevGovActionId(int govActionType, String anchorUrl, byte[] anchorHash)
      implements Failure {
    public InvalidPrevGovActionId {
      Objects.requireNonNull(anchorUrl, "anchorUrl");
      anchorHash = copy(anchorHash);
    }

    @Override
    public byte[] anchorHash() {
      return copy(anchorHash);
    }
  }

  public record MissingCostModels(List<Integer> languages) implements Failure {
    public MissingCostModels {
      languages = List.copyOf(languages);
    }
  }

  /**
   * Script collection failed: a script's context could not be built ({@code CollectErrors
   * [BadTranslation contextError]}). {@code contextError} is the era's {@code ContextError} as the
   * node encoded it, e.g. {@code [14, coin]} for a treasury donation a PlutusV1/V2 script cannot
   * see.
   */
  public record BadTranslation(byte[] contextError) implements Failure {
    public BadTranslation {
      contextError = copy(contextError);
    }

    @Override
    public byte[] contextError() {
      return copy(contextError);
    }
  }

  /**
   * The {@code is_valid} tag disagreed with phase-2 evaluation. An empty {@code failures} is
   * upstream's {@code PassedUnexpectedly} (the transaction claimed invalid and every script
   * passed); a non-empty one is {@code FailedUnexpectedly}, one entry per failing script.
   */
  public record ValidationTagMismatch(boolean declaredValid, List<PlutusFailure> failures)
      implements Failure {
    public ValidationTagMismatch {
      failures = List.copyOf(failures);
    }
  }

  /** One failing script: free-form diagnostic text plus the (possibly empty) replay blob. */
  public record PlutusFailure(String description, byte[] reconstructionDetail) {
    public PlutusFailure {
      reconstructionDetail = copy(reconstructionDetail);
    }

    @Override
    public byte[] reconstructionDetail() {
      return copy(reconstructionDetail);
    }
  }

  /**
   * A {@code HardForkInitiation} whose protocol version does not follow the previous one.
   *
   * @param prevAction the previous hard-fork action ({@code StrictMaybe GovPurposeId}); <b>{@code
   *     null}</b> when there is none, so read it through {@link #previousAction()}
   */
  public record ProposalCantFollow(
      LedgerTransactionProjection.Input prevAction,
      long proposedMajor,
      java.math.BigInteger proposedMinor,
      long currentMajor,
      java.math.BigInteger currentMinor)
      implements Failure {

    /** Minors that fit an unsigned {@code long}; the minor is a {@code Natural}, held exactly. */
    public ProposalCantFollow(
        LedgerTransactionProjection.Input prevAction,
        long proposedMajor,
        long proposedMinor,
        long currentMajor,
        long currentMinor) {
      this(
          prevAction,
          proposedMajor,
          com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion.unsignedMinor(proposedMinor),
          currentMajor,
          com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion.unsignedMinor(currentMinor));
    }

    /** {@link #prevAction()} without the null: empty when the proposal names no previous action. */
    public Optional<LedgerTransactionProjection.Input> previousAction() {
      return Optional.ofNullable(prevAction);
    }
  }

  public record InvalidGuardrailsScriptHash(byte[] provided, byte[] expected) implements Failure {
    public InvalidGuardrailsScriptHash {
      provided = copyNullable(provided);
      expected = copyNullable(expected);
    }

    @Override
    public byte[] provided() {
      return copyNullable(provided);
    }

    @Override
    public byte[] expected() {
      return copyNullable(expected);
    }
  }

  private static Failure project(ConwayApplyTxErr failure) {
    return switch (failure) {
      case ConwayApplyTxErr.BadInputsUtxo f -> new BadInputsUtxo(inputs(f.inputs()));
      case ConwayApplyTxErr.FeeTooSmall f -> new FeeTooSmall(f.minFee(), f.suppliedFee());
      case ConwayApplyTxErr.InputSetEmpty ignored -> new InputSetEmpty();
      case ConwayApplyTxErr.MaxTxSize f -> new MaxTxSize(f.measured(), f.max());
      case ConwayApplyTxErr.InvalidMetadata ignored -> new InvalidMetadata();
      case ConwayApplyTxErr.MissingScripts f -> new MissingScripts(f.scriptHashes());
      case ConwayApplyTxErr.FailingNativeScripts f -> new FailingNativeScripts(f.scriptHashes());
      case ConwayApplyTxErr.ExtraneousScripts f -> new ExtraneousScripts(f.scriptHashes());
      case ConwayApplyTxErr.MalformedScripts f -> new MalformedScripts(f.scriptHashes());
      case ConwayApplyTxErr.MalformedReferenceScripts f ->
          new MalformedReferenceScripts(f.scriptHashes());
      case ConwayApplyTxErr.MissingMetadataHash f -> new MissingMetadataHash(f.auxDataHash());
      case ConwayApplyTxErr.MissingMetadata f -> new MissingMetadata(f.auxDataHash());
      case ConwayApplyTxErr.MissingSignatories f -> new MissingSignatories(f.keyHashes());
      case ConwayApplyTxErr.NoCollateralInputs ignored -> new NoCollateralInputs();
      case ConwayApplyTxErr.InvalidWitnesses f -> new InvalidWitnesses(f.vkeys());
      case ConwayApplyTxErr.OutsideValidityInterval f ->
          new OutsideValidityInterval(f.invalidBefore(), f.invalidHereafter(), f.currentSlot());
      case ConwayApplyTxErr.ConflictingMetadataHash f ->
          new ConflictingMetadataHash(f.provided(), f.computed());
      case ConwayApplyTxErr.InsufficientCollateral f ->
          new InsufficientCollateral(f.balanceComputed(), f.required());
      case ConwayApplyTxErr.IncorrectTotalCollateral f ->
          new IncorrectTotalCollateral(f.collateralProvided(), f.declared());
      case ConwayApplyTxErr.OutsideForecast f -> new OutsideForecast(f.slot());
      case ConwayApplyTxErr.ValueNotConserved f ->
          new ValueNotConserved(
              LedgerApplyTxErrorProjection.consumed(f), LedgerApplyTxErrorProjection.produced(f));
      case ConwayApplyTxErr.NonAdaCollateral f ->
          new NonAdaCollateral(LedgerApplyTxErrorProjection.collateral(f));
      case ConwayApplyTxErr.ExecutionUnitsTooLarge f ->
          new ExecutionUnitsTooLarge(f.providedMem(), f.providedSteps(), f.maxMem(), f.maxSteps());
      case ConwayApplyTxErr.WrongNetwork f -> new WrongNetwork(f.network(), f.addresses());
      case ConwayApplyTxErr.WrongNetworkWithdrawal f ->
          new WrongNetworkWithdrawal(f.network(), f.rewardAccounts());
      case ConwayApplyTxErr.WrongNetworkInTxBody f ->
          new WrongNetworkInTxBody(f.expected(), f.supplied());
      case ConwayApplyTxErr.ProposalReturnAccountDoesNotExist f ->
          new ProposalReturnAccountDoesNotExist(f.rewardAccount());
      case ConwayApplyTxErr.GovernanceProposalDepositMismatch f ->
          new GovernanceProposalDepositMismatch(f.provided(), f.required());
      case ConwayApplyTxErr.OutputTooBig f ->
          new OutputTooBig(f.outputs().stream().map(LedgerApplyTxErrorProjection::output).toList());
      case ConwayApplyTxErr.BabbageOutputTooSmall f ->
          new BabbageOutputTooSmall(
              f.entries().stream()
                  .map(
                      entry ->
                          new BabbageOutputTooSmall.Entry(
                              LedgerApplyTxErrorProjection.output(entry.output()),
                              entry.minimumRequired()))
                  .toList());
      case ConwayApplyTxErr.BabbageNonDisjointRefInputs f ->
          new BabbageNonDisjointRefInputs(inputs(f.inputs()));
      case ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep f ->
          new WithdrawalsNotDelegatedToDRep(f.stakeKeyHashes());
      case ConwayApplyTxErr.WithdrawalsMissingAccounts f ->
          new WithdrawalsMissingAccounts(
              f.withdrawals().stream()
                  .map(e -> new WithdrawalsMissingAccounts.Entry(e.rewardAccount(), e.declared()))
                  .toList());
      case ConwayApplyTxErr.IncompleteWithdrawals f ->
          new IncompleteWithdrawals(
              f.withdrawals().stream()
                  .map(
                      m ->
                          new IncompleteWithdrawals.Mismatch(
                              m.rewardAccount(), m.supplied(), m.expected()))
                  .toList());
      case ConwayApplyTxErr.ExceededBalancesInWithdrawals f ->
          new ExceededBalancesInWithdrawals(
              f.withdrawals().stream()
                  .map(
                      m ->
                          new IncompleteWithdrawals.Mismatch(
                              m.rewardAccount(), m.supplied(), m.expected()))
                  .toList());
      case ConwayApplyTxErr.ConflictingCommitteeUpdate f ->
          new ConflictingCommitteeUpdate(
              f.members().stream().map(LedgerApplyTxErrorDecoder::cred).toList());
      case ConwayApplyTxErr.DRepAlreadyRegistered f -> new DRepAlreadyRegistered(cred(f.drep()));
      case ConwayApplyTxErr.DRepNotRegistered f -> new DRepNotRegistered(cred(f.drep()));
      case ConwayApplyTxErr.UnknownCommitteeMember f ->
          new UnknownCommitteeMember(cred(f.member()));
      case ConwayApplyTxErr.CommitteeHasPreviouslyResigned f ->
          new CommitteeHasPreviouslyResigned(cred(f.member()));
      case ConwayApplyTxErr.GovActionsDoNotExist f ->
          new GovActionsDoNotExist(inputs(f.govActions()));
      case ConwayApplyTxErr.DRepIncorrectDeposit f ->
          new DRepIncorrectDeposit(f.provided(), f.expected());
      case ConwayApplyTxErr.DRepIncorrectRefund f ->
          new DRepIncorrectRefund(f.provided(), f.expected());
      case ConwayApplyTxErr.DelegIncorrectDeposit f -> new DelegIncorrectDeposit(f.deposit());
      case ConwayApplyTxErr.DelegRefundMismatch f ->
          new DelegRefundMismatch(f.provided(), f.expected());
      case ConwayApplyTxErr.MalformedProposal f ->
          new MalformedProposal(
              f.prevAction().map(LedgerApplyTxErrorDecoder::input),
              f.protocolParamUpdate(),
              f.guardrailScriptHash());
      case ConwayApplyTxErr.ExpirationEpochTooSmall f ->
          new ExpirationEpochTooSmall(
              f.members().stream()
                  .map(m -> new ExpirationEpochTooSmall.Member(cred(m.credential()), m.epoch()))
                  .toList());
      case ConwayApplyTxErr.DisallowedVotesDuringBootstrap f ->
          new DisallowedVotesDuringBootstrap(votes(f.votes()));
      case ConwayApplyTxErr.UnspendableUtxoNoDatumHash f ->
          new UnspendableUtxoNoDatumHash(inputs(f.inputs()));
      case ConwayApplyTxErr.VotersDoNotExist f ->
          new VotersDoNotExist(f.voters().stream().map(LedgerApplyTxErrorDecoder::voter).toList());
      case ConwayApplyTxErr.UnelectedCommitteeVoters f ->
          new UnelectedCommitteeVoters(
              f.hotCredentials().stream().map(LedgerApplyTxErrorDecoder::cred).toList());
      case ConwayApplyTxErr.MempoolFailure f -> new MempoolFailure(f.text());
      case ConwayApplyTxErr.DisallowedVoters f -> new DisallowedVoters(votes(f.votes()));
      case ConwayApplyTxErr.VotingOnExpiredActions f ->
          new VotingOnExpiredActions(votes(f.votes()));
      case ConwayApplyTxErr.RefScriptsSizeTooBig f ->
          new RefScriptsSizeTooBig(f.measured(), f.max());
      case ConwayApplyTxErr.StakeKeyAlreadyRegistered f ->
          new StakeKeyAlreadyRegistered(cred(f.cred()));
      case ConwayApplyTxErr.StakeKeyNotRegistered f -> new StakeKeyNotRegistered(cred(f.cred()));
      case ConwayApplyTxErr.StakeKeyNonZeroBalance f -> new StakeKeyNonZeroBalance(f.balance());
      case ConwayApplyTxErr.DelegateeStakePoolNotRegistered f ->
          new DelegateeStakePoolNotRegistered(f.poolKeyHash());
      case ConwayApplyTxErr.DelegDepositMismatch f ->
          new DelegDepositMismatch(f.provided(), f.expected());
      case ConwayApplyTxErr.PoolNotRegistered f -> new PoolNotRegistered(f.poolKeyHash());
      case ConwayApplyTxErr.StakePoolCostTooLow f ->
          new StakePoolCostTooLow(f.declared(), f.minimum());
      case ConwayApplyTxErr.StakePoolRetirementWrongEpoch f ->
          new StakePoolRetirementWrongEpoch(
              f.currentEpoch(), f.declaredEpoch(), f.firstInvalidEpoch());
      case ConwayApplyTxErr.PoolMetadataHashTooBig f ->
          new PoolMetadataHashTooBig(f.poolKeyHash(), f.computedSize());
      case ConwayApplyTxErr.DelegateeDRepNotRegistered f ->
          new DelegateeDRepNotRegistered(cred(f.drep()));
      case ConwayApplyTxErr.WrongNetworkPool f ->
          new WrongNetworkPool(f.expectedNetId(), f.suppliedNetId(), f.poolKeyHash());
      case ConwayApplyTxErr.ProposalNetworkMismatch f ->
          new ProposalNetworkMismatch(f.rewardAccount(), f.expectedNetwork());
      case ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch f ->
          new TreasuryWithdrawalNetworkMismatch(f.rewardAccounts(), f.expectedNetwork());
      case ConwayApplyTxErr.ZeroTreasuryWithdrawals ignored -> new ZeroTreasuryWithdrawals();
      case ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist f ->
          new TreasuryWithdrawalReturnAccountsDoNotExist(f.rewardAccounts());
      case ConwayApplyTxErr.DisallowedProposalDuringBootstrap ignored ->
          new DisallowedProposalDuringBootstrap();
      case ConwayApplyTxErr.TreasuryValueMismatch f ->
          new TreasuryValueMismatch(f.computed(), f.provided());
      case ConwayApplyTxErr.MissingRequiredDatums f ->
          new MissingRequiredDatums(f.missing(), f.received());
      case ConwayApplyTxErr.NotAllowedSupplementalDatums f ->
          new NotAllowedSupplementalDatums(f.notAllowed(), f.allowed());
      case ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered f ->
          new StakePoolVrfKeyAlreadyRegistered(f.poolKeyHash(), f.vrfKeyHash());
      case ConwayApplyTxErr.BlsKeyInvalidProofOfPossession f ->
          new BlsKeyInvalidProofOfPossession(f.poolKeyHash(), f.blsPubKey(), f.possessionProof());
      case ConwayApplyTxErr.BlsKeyAlreadyRegistered f ->
          new BlsKeyAlreadyRegistered(f.poolKeyHash(), f.blsPubKey(), f.possessionProof());
      case ConwayApplyTxErr.TooManyCollateralInputs f ->
          new TooManyCollateralInputs(f.maximum(), f.counted());
      case ConwayApplyTxErr.BootstrapAddrAttrsTooBig f ->
          new BootstrapAddrAttrsTooBig(
              f.outputs().stream().map(LedgerApplyTxErrorProjection::output).toList());
      case ConwayApplyTxErr.ExtraneousRedeemers f ->
          new ExtraneousRedeemers(
              f.pointers().stream()
                  .map(pointer -> new RedeemerPointer(pointer.purpose(), pointer.index()))
                  .toList());
      case ConwayApplyTxErr.ScriptIntegrityHashMismatch f ->
          new ScriptIntegrityHashMismatch(f.provided(), f.computed());
      case ConwayApplyTxErr.ScriptsNotPaidUtxo f ->
          new ScriptsNotPaidUtxo(
              f.entries().stream()
                  .map(
                      entry ->
                          new CollateralEntry(
                              input(entry.input()),
                              LedgerApplyTxErrorProjection.output(entry.output())))
                  .toList());
      case ConwayApplyTxErr.MissingRedeemers f ->
          new MissingRedeemers(
              f.redeemers().stream()
                  .map(
                      redeemer ->
                          new SpendRedeemer(
                              redeemer.input() == null ? null : input(redeemer.input()),
                              redeemer.scriptHash(),
                              redeemer.purposeTag(),
                              redeemer.rawItem()))
                  .toList());
      case ConwayApplyTxErr.InvalidPrevGovActionId f ->
          new InvalidPrevGovActionId(f.govActionType(), f.anchorUrl(), f.anchorHash());
      case ConwayApplyTxErr.MissingCostModels f -> new MissingCostModels(f.languages());
      case ConwayApplyTxErr.BadTranslation f -> new BadTranslation(f.contextError());
      case ConwayApplyTxErr.ValidationTagMismatch f ->
          new ValidationTagMismatch(
              f.declaredValid(),
              f.failures().stream()
                  .map(
                      plutus ->
                          new PlutusFailure(plutus.description(), plutus.reconstructionDetail()))
                  .toList());
      case ConwayApplyTxErr.ProposalCantFollow f ->
          new ProposalCantFollow(
              f.prevAction() == null ? null : input(f.prevAction()),
              f.proposedMajor(),
              f.proposedMinor(),
              f.currentMajor(),
              f.currentMinor());
      case ConwayApplyTxErr.InvalidGuardrailsScriptHash f ->
          new InvalidGuardrailsScriptHash(f.provided(), f.expected());
    };
  }

  private static List<LedgerTransactionProjection.Input> inputs(List<Transaction.Input> inputs) {
    return inputs.stream().map(LedgerApplyTxErrorDecoder::input).toList();
  }

  private static LedgerTransactionProjection.Input input(Transaction.Input input) {
    return new LedgerTransactionProjection.Input(input.txId(), input.index());
  }

  private static Cred cred(ConwayApplyTxErr.Cred cred) {
    return new Cred(cred.kind(), cred.hash());
  }

  private static Voter voter(ConwayApplyTxErr.Voter voter) {
    return new Voter(voter.tag(), voter.hash());
  }

  private static List<VoterVote> votes(List<ConwayApplyTxErr.VoterVote> votes) {
    return votes.stream()
        .map(vote -> new VoterVote(voter(vote.voter()), input(vote.proposal())))
        .toList();
  }

  private static byte[] copy(byte[] bytes) {
    return Objects.requireNonNull(bytes, "bytes").clone();
  }

  private static byte[] copyNullable(byte[] bytes) {
    return bytes == null ? null : bytes.clone();
  }

  private static List<byte[]> copyBytes(List<byte[]> values) {
    Objects.requireNonNull(values, "values");
    return values.stream().map(LedgerApplyTxErrorDecoder::copy).toList();
  }
}
