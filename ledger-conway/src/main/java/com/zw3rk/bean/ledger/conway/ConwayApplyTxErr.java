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

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A structured Conway LEDGER predicate failure — the inner payload of a LocalTxSubmission {@code
 * MsgRejectTx} reject reason. cardano-cli decodes the reject reason as a {@code HardForkApplyTxErr}
 * (an N-ary sum over the Cardano eras), so bean must emit a structurally-valid Conway {@code
 * ApplyTxError} rather than the text string it historically used (which made the client die with
 * {@code DeserialiseFailure … "expected list len"}; see {@code
 * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}).
 *
 * <p>This is a {@code sealed} hierarchy modelling the Conway UTXO/UTXOW predicate failures bean
 * decodes from a node's reject reason (to map them to typed Ogmios {@code SubmitTransactionFailure}
 * codes) and/or produces from its own mempool. It covers the common rejections — bad inputs, fee,
 * size, empty/no-collateral inputs, and the witness/script/metadata failures — and grows as more of
 * the (complex-argument) long tail is modelled. The wire encoding — including the HardFork +
 * era-index envelope and the authoritative Conway {@code Sum} tags — lives in {@link
 * HardForkApplyTxErrCodec}, kept separate so the data model stays codec-agnostic.
 */
public sealed interface ConwayApplyTxErr
    permits ConwayApplyTxErr.BadInputsUtxo,
        ConwayApplyTxErr.FeeTooSmall,
        ConwayApplyTxErr.InputSetEmpty,
        ConwayApplyTxErr.MaxTxSize,
        ConwayApplyTxErr.InvalidMetadata,
        ConwayApplyTxErr.MissingScripts,
        ConwayApplyTxErr.FailingNativeScripts,
        ConwayApplyTxErr.ExtraneousScripts,
        ConwayApplyTxErr.MalformedScripts,
        ConwayApplyTxErr.MissingMetadataHash,
        ConwayApplyTxErr.MissingMetadata,
        ConwayApplyTxErr.MissingSignatories,
        ConwayApplyTxErr.NoCollateralInputs,
        ConwayApplyTxErr.InvalidWitnesses,
        ConwayApplyTxErr.OutsideValidityInterval,
        ConwayApplyTxErr.ConflictingMetadataHash,
        ConwayApplyTxErr.InsufficientCollateral,
        ConwayApplyTxErr.IncorrectTotalCollateral,
        ConwayApplyTxErr.OutsideForecast,
        ConwayApplyTxErr.ValueNotConserved,
        ConwayApplyTxErr.NonAdaCollateral,
        ConwayApplyTxErr.ExecutionUnitsTooLarge,
        ConwayApplyTxErr.WrongNetwork,
        ConwayApplyTxErr.GovernanceProposalDepositMismatch,
        ConwayApplyTxErr.OutputTooBig,
        ConwayApplyTxErr.BabbageOutputTooSmall,
        ConwayApplyTxErr.BabbageNonDisjointRefInputs,
        ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep,
        ConwayApplyTxErr.WithdrawalsMissingAccounts,
        ConwayApplyTxErr.IncompleteWithdrawals,
        ConwayApplyTxErr.ExceededBalancesInWithdrawals,
        ConwayApplyTxErr.ConflictingCommitteeUpdate,
        ConwayApplyTxErr.DRepAlreadyRegistered,
        ConwayApplyTxErr.DRepNotRegistered,
        ConwayApplyTxErr.UnknownCommitteeMember,
        ConwayApplyTxErr.CommitteeHasPreviouslyResigned,
        ConwayApplyTxErr.GovActionsDoNotExist,
        ConwayApplyTxErr.DRepIncorrectDeposit,
        ConwayApplyTxErr.VotersDoNotExist,
        ConwayApplyTxErr.DisallowedVoters,
        ConwayApplyTxErr.VotingOnExpiredActions,
        ConwayApplyTxErr.RefScriptsSizeTooBig,
        ConwayApplyTxErr.StakeKeyAlreadyRegistered,
        ConwayApplyTxErr.StakeKeyNotRegistered,
        ConwayApplyTxErr.StakeKeyNonZeroBalance,
        ConwayApplyTxErr.DelegateeStakePoolNotRegistered,
        ConwayApplyTxErr.DelegDepositMismatch,
        ConwayApplyTxErr.PoolNotRegistered,
        ConwayApplyTxErr.StakePoolCostTooLow,
        ConwayApplyTxErr.StakePoolRetirementWrongEpoch,
        ConwayApplyTxErr.PoolMetadataHashTooBig,
        ConwayApplyTxErr.DelegateeDRepNotRegistered,
        ConwayApplyTxErr.WrongNetworkPool,
        ConwayApplyTxErr.ProposalNetworkMismatch,
        ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch,
        ConwayApplyTxErr.ZeroTreasuryWithdrawals,
        ConwayApplyTxErr.DisallowedProposalDuringBootstrap,
        ConwayApplyTxErr.TreasuryValueMismatch,
        ConwayApplyTxErr.MissingRequiredDatums,
        ConwayApplyTxErr.NotAllowedSupplementalDatums,
        ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered,
        ConwayApplyTxErr.BlsKeyInvalidProofOfPossession,
        ConwayApplyTxErr.BlsKeyAlreadyRegistered,
        ConwayApplyTxErr.TooManyCollateralInputs,
        ConwayApplyTxErr.BootstrapAddrAttrsTooBig,
        ConwayApplyTxErr.ExtraneousRedeemers,
        ConwayApplyTxErr.ScriptIntegrityHashMismatch,
        ConwayApplyTxErr.ScriptsNotPaidUtxo,
        ConwayApplyTxErr.MissingRedeemers,
        ConwayApplyTxErr.InvalidPrevGovActionId,
        ConwayApplyTxErr.MissingCostModels,
        ConwayApplyTxErr.BadTranslation,
        ConwayApplyTxErr.ValidationTagMismatch,
        ConwayApplyTxErr.ProposalCantFollow,
        ConwayApplyTxErr.InvalidGuardrailsScriptHash,
        ConwayApplyTxErr.MalformedReferenceScripts,
        ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist,
        ConwayApplyTxErr.UnelectedCommitteeVoters,
        ConwayApplyTxErr.MempoolFailure,
        ConwayApplyTxErr.WrongNetworkWithdrawal,
        ConwayApplyTxErr.WrongNetworkInTxBody,
        ConwayApplyTxErr.ProposalReturnAccountDoesNotExist,
        ConwayApplyTxErr.DelegIncorrectDeposit,
        ConwayApplyTxErr.DelegRefundMismatch,
        ConwayApplyTxErr.DRepIncorrectRefund,
        ConwayApplyTxErr.DisallowedVotesDuringBootstrap,
        ConwayApplyTxErr.MalformedProposal,
        ConwayApplyTxErr.ExpirationEpochTooSmall,
        ConwayApplyTxErr.UnspendableUtxoNoDatumHash {

  /**
   * {@code AlonzoUtxoPredFailure.BadInputsUTxO} — one or more transaction inputs are not present in
   * the UTxO. bean raises this as {@code "input not found in UTxO"} ({@link LedgerValidator}); the
   * Haskell ledger nests it Conway {@code UTXOW → UTXO → AlonzoInBabbage → BadInputsUTxO} and
   * cardano-cli prints it as {@code BadInputsUTxO (fromList [<txin> …])}.
   *
   * <p>The {@code inputs} are defensively copied; their order is irrelevant here (the encoder sorts
   * them into the Haskell {@code Set} ordering).
   */
  record BadInputsUtxo(List<Transaction.Input> inputs) implements ConwayApplyTxErr {
    public BadInputsUtxo {
      inputs = List.copyOf(inputs);
      if (inputs.isEmpty()) {
        throw new IllegalArgumentException("BadInputsUtxo requires >= 1 input");
      }
    }
  }

  /**
   * {@code AlonzoUtxoPredFailure.FeeTooSmallUTxO minFee theFee} — the transaction's fee is below
   * the protocol-parameter minimum. bean raises this from {@code requireMinFee} ({@link
   * LedgerValidator}); the Haskell ledger carries the expected {@code minFee} and the supplied
   * {@code theFee} (both {@code Coin}), in that order.
   */
  record FeeTooSmall(long minFee, long suppliedFee) implements ConwayApplyTxErr {
    public FeeTooSmall {
      if (minFee < 0 || suppliedFee < 0) {
        throw new IllegalArgumentException("Coin must be non-negative");
      }
    }
  }

  /** {@code ConwayUtxoPredFailure.InputSetEmptyUTxO} (Sum 4, no args) — the tx spends no inputs. */
  record InputSetEmpty() implements ConwayApplyTxErr {}

  /**
   * {@code ConwayUtxoPredFailure.MaxTxSizeUTxO (Mismatch RelLTEQ Word32)} (Sum 3) — the serialized
   * transaction exceeds the protocol max size. Encoded {@code ToGroup mm} (no swap, unlike {@code
   * FeeTooSmall}): {@code EncCBORGroup(Mismatch) = [mismatchSupplied, mismatchExpected]}, i.e. the
   * wire is {@code [measured, max]}.
   */
  record MaxTxSize(long measured, long max) implements ConwayApplyTxErr {}

  /**
   * {@code ConwayUtxowPredFailure.InvalidMetadata} (UTXOW Sum 8, no args) — the transaction's
   * auxiliary data (metadata) is structurally invalid. This sits at the UTXOW level (a sibling of
   * {@code UtxoFailure}), not under the UTXO rule.
   */
  record InvalidMetadata() implements ConwayApplyTxErr {}

  // ── UTXOW witness failures carrying a NonEmptySet of 28-byte script hashes (tag 258 + array) ──

  /** {@code MissingScriptWitnessesUTXOW} (UTXOW Sum 3) — required script witnesses are absent. */
  record MissingScripts(List<byte[]> scriptHashes) implements ConwayApplyTxErr {
    public MissingScripts {
      scriptHashes = copyHashes(scriptHashes);
    }
  }

  /**
   * {@code ScriptWitnessNotValidatingUTXOW} (UTXOW Sum 4) — native scripts that do not validate.
   */
  record FailingNativeScripts(List<byte[]> scriptHashes) implements ConwayApplyTxErr {
    public FailingNativeScripts {
      scriptHashes = copyHashes(scriptHashes);
    }
  }

  /**
   * {@code ExtraneousScriptWitnessesUTXOW} (UTXOW Sum 9) — script witnesses the tx does not need.
   */
  record ExtraneousScripts(List<byte[]> scriptHashes) implements ConwayApplyTxErr {
    public ExtraneousScripts {
      scriptHashes = copyHashes(scriptHashes);
    }
  }

  /**
   * {@code MalformedScriptWitnesses} (UTXOW Sum 16) — the witness-set scripts that fail to
   * deserialize. This is the witness half only: the reference-script half is the separate {@link
   * MalformedReferenceScripts} (Sum 17).
   */
  record MalformedScripts(List<byte[]> scriptHashes) implements ConwayApplyTxErr {
    public MalformedScripts {
      scriptHashes = copyHashes(scriptHashes);
    }
  }

  /**
   * {@code MissingTxBodyMetadataHash} (UTXOW Sum 5) — tx has metadata but the body lacks its hash.
   */
  record MissingMetadataHash(byte[] auxDataHash) implements ConwayApplyTxErr {
    public MissingMetadataHash {
      auxDataHash = auxDataHash.clone();
    }
  }

  /**
   * {@code MissingTxMetadata} (UTXOW Sum 6) — the body declares a metadata hash but none is given.
   */
  record MissingMetadata(byte[] auxDataHash) implements ConwayApplyTxErr {
    public MissingMetadata {
      auxDataHash = auxDataHash.clone();
    }
  }

  /**
   * {@code MissingVKeyWitnessesUTXOW} (UTXOW Sum 2) — required verification-key witnesses (by their
   * 28-byte key hash) are absent. A {@code NonEmptySet (KeyHash Witness)}.
   */
  record MissingSignatories(List<byte[]> keyHashes) implements ConwayApplyTxErr {
    public MissingSignatories {
      keyHashes = copyHashes(keyHashes);
    }
  }

  /**
   * {@code NoCollateralInputs} (UTXO Sum 19, no args) — a script tx supplies no collateral input.
   */
  record NoCollateralInputs() implements ConwayApplyTxErr {}

  /**
   * {@code InvalidWitnessesUTXOW} (UTXOW Sum 1) — verification keys whose signatures do not verify.
   * A {@code NonEmpty (VKey Witness)} — a plain CBOR list (insertion order, <b>no</b> set tag) of
   * 32-byte verification keys (distinct from the {@code NonEmptySet} script-hash failures).
   */
  record InvalidWitnesses(List<byte[]> vkeys) implements ConwayApplyTxErr {
    public InvalidWitnesses {
      vkeys = copyHashes(vkeys);
    }
  }

  /**
   * {@code OutsideValidityIntervalUTxO} (UTXO Sum 2) — the current slot is outside the tx's
   * validity interval. Carries the {@code ValidityInterval} ({@code invalidBefore}/{@code
   * invalidHereafter}, each a {@code StrictMaybe SlotNo}) and the current slot.
   */
  record OutsideValidityInterval(
      OptionalLong invalidBefore, OptionalLong invalidHereafter, long currentSlot)
      implements ConwayApplyTxErr {}

  /**
   * {@code ConflictingMetadataHash} (UTXOW Sum 7) — the metadata hash in the tx body does not match
   * the hash of the supplied metadata. A {@code Mismatch RelEQ TxAuxDataHash} encoded {@code
   * ToGroup} (no swap) → wire {@code [supplied, expected]} = {@code [provided, computed]} (the
   * verified ledger {@code Mismatch} convention: supplied = the tx-provided value, expected = the
   * ledger-computed one). Both are 32-byte (Blake2b-256) hashes.
   */
  record ConflictingMetadataHash(byte[] provided, byte[] computed) implements ConwayApplyTxErr {
    public ConflictingMetadataHash {
      provided = provided.clone();
      computed = computed.clone();
    }
  }

  /**
   * {@code InsufficientCollateral} (UTXO Sum 12) — the collateral balance is below the required
   * amount for the fee. Args {@code DeltaCoin balanceComputed} (may be negative) then {@code Coin
   * required}. Maps to 3128 {@code {providedCollateral (Value<Delta>), minimumRequiredCollateral}}.
   */
  record InsufficientCollateral(long balanceComputed, long required) implements ConwayApplyTxErr {}

  /**
   * {@code IncorrectTotalCollateralField} (UTXO Sum 20) — the tx body's declared total-collateral
   * does not match the computed one. Args {@code DeltaCoin collateralProvided} (computed, may be
   * negative) then {@code Coin declared}. Maps to 3135 {@code {computedTotalCollateral
   * (Value<Delta>), declaredTotalCollateral}}.
   */
  record IncorrectTotalCollateral(long collateralProvided, long declared)
      implements ConwayApplyTxErr {}

  /**
   * {@code OutsideForecast} (UTXO Sum 17) — a slot in the tx's validity interval is beyond the
   * stability window the ledger can forecast. Carries the single offending {@code SlotNo}. Maps to
   * 3130 {@code {unforeseeableSlot}}.
   */
  record OutsideForecast(long slot) implements ConwayApplyTxErr {}

  /**
   * {@code ValueNotConservedUTxO} (UTXO Sum 6) — the value the tx consumes (inputs + minted +
   * withdrawals + refunds) does not equal the value it produces (outputs + fee + deposits). A
   * {@code Mismatch RelEQ Value} encoded {@code ToGroup} (no swap) → wire {@code [consumed,
   * produced]} (the verified construction: {@code mismatchSupplied = consumedValue}, {@code
   * mismatchExpected = producedValue}). Each side is a MaryValue (coin + multi-asset bundle). Maps
   * to 3123 {@code {valueConsumed, valueProduced}}.
   */
  record ValueNotConserved(
      long consumedCoin, MultiAsset consumed, long producedCoin, MultiAsset produced)
      implements ConwayApplyTxErr {}

  /**
   * {@code ConwayWithdrawalsMissingAccounts} (LEDGER Sum 8) — the transaction withdraws from a
   * reward account that does not exist: the staking credential is not registered (or the account
   * address is on the wrong network). Upstream {@code withdrawalsThatDoNotDrainAccounts} classifies
   * a withdrawal this way when {@code lookupAccountState} returns {@code Nothing}, i.e.
   * registration — <b>not</b> a non-zero balance — is the membership test.
   *
   * <p>Carries the offending withdrawals as {@code (29-byte rewardAccount, declared coin)} pairs,
   * mirroring upstream's {@code Withdrawals} map argument.
   */
  record WithdrawalsMissingAccounts(List<Entry> withdrawals) implements ConwayApplyTxErr {
    public WithdrawalsMissingAccounts {
      withdrawals = List.copyOf(withdrawals);
    }

    /** One missing-account withdrawal: the reward account and the coin the transaction declared. */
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

  /**
   * {@code ConwayIncompleteWithdrawals} (LEDGER Sum 9) — the transaction withdraws an amount that
   * is not the reward account's <em>entire</em> balance. Cardano requires a withdrawal to drain the
   * account exactly; upstream reports each offender as a {@code Mismatch RelEQ Coin} whose supplied
   * side is the declared withdrawal and whose expected side is the account's actual balance.
   *
   * <p>Note this can become true for an already-admitted transaction: any later credit to the named
   * account (most commonly the epoch-boundary reward payout) raises the balance the withdrawal must
   * match, so the verdict is a function of live state rather than of the transaction alone (#204).
   */
  record IncompleteWithdrawals(List<Mismatch> withdrawals) implements ConwayApplyTxErr {
    public IncompleteWithdrawals {
      withdrawals = List.copyOf(withdrawals);
    }

    /**
     * One incomplete withdrawal. Field order follows upstream {@code Mismatch}: {@code supplied} is
     * what the transaction declared, {@code expected} is the account's actual balance.
     */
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
   * {@code ExceededBalancesInWithdrawals} — the Dijkstra {@code prototype-2026w36} sibling of
   * {@link IncompleteWithdrawals}: a transaction withdraws <em>more</em> than its reward account
   * holds.
   *
   * <p>cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0} moved the withdrawal check
   * from Dijkstra's LEDGER rule to the new ENTITIES rule and split it by {@code plutusLegacyMode}
   * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:329-354}): a legacy
   * transaction still has to drain the account exactly ({@code IncompleteWithdrawals}), while every
   * other transaction is judged by {@code withdrawalsThatExceedAccountBalance} — {@code declared <=
   * balance} — and fails this way when it declares more ({@code Entities.hs:114}, sum tag 3).
   *
   * <p>Upstream's payload is a {@code NonEmptyMap AccountAddress (Mismatch RelLTEQ Coin)}; the
   * {@code Mismatch} field order is the same as the exact-drain failure's ({@code supplied} = the
   * declared withdrawal, {@code expected} = the account balance), so the component is reused rather
   * than duplicated.
   *
   * <p>Dijkstra-only: Conway still runs {@code testIncompleteAndMissingWithdrawals} at the same
   * upstream revision ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398}), so
   * a Conway or {@code prototype-2026w35} transaction can never produce this failure.
   */
  record ExceededBalancesInWithdrawals(List<IncompleteWithdrawals.Mismatch> withdrawals)
      implements ConwayApplyTxErr {
    public ExceededBalancesInWithdrawals {
      withdrawals = List.copyOf(withdrawals);
    }
  }

  /**
   * {@code CollateralContainsNonADA} (UTXO Sum 15) — a collateral input holds non-ada assets (only
   * ada is allowed as collateral). Carries the offending {@code Value} (a MaryValue). Maps to 3133
   * {@code {unsuitableCollateralValue}}.
   */
  record NonAdaCollateral(long coin, MultiAsset assets) implements ConwayApplyTxErr {}

  /**
   * {@code ExUnitsTooBigUTxO} (UTXO Sum 14) — the tx's total Plutus execution units exceed the
   * protocol maximum. A {@code Mismatch ExUnits} encoded {@code ToGroup (swapMismatch mm)}
   * (swapped, like {@code FeeTooSmall}) → wire {@code [max, provided]}, each {@code ExUnits =
   * [memory, steps]}. Maps to 3134 {@code {providedExecutionUnits, maximumExecutionUnits}} (each
   * {@code {memory,cpu}}).
   */
  record ExecutionUnitsTooLarge(long providedMem, long providedSteps, long maxMem, long maxSteps)
      implements ConwayApplyTxErr {}

  /**
   * {@code WrongNetwork} (UTXO Sum 7) — the tx references payment/stake addresses bound to a
   * different network. Carries the expected {@code Network} (0 = testnet, 1 = mainnet) and the
   * {@code NonEmptySet Addr} of offending raw addresses. Maps to 3124 {@code NetworkMismatch} with
   * {@code discriminatedType:"address"} + the Bech32-rendered {@code invalidEntities}.
   */
  record WrongNetwork(int network, List<byte[]> addresses) implements ConwayApplyTxErr {
    public WrongNetwork {
      addresses = copyHashes(addresses);
    }
  }

  /**
   * {@code WrongNetworkWithdrawal} (UTXO Sum 8) — withdrawal reward accounts bound to a different
   * network. Wire {@code [8, expectedNetwork, NonEmptySet AccountAddress]} (tag 258 set of raw
   * account bytes). Conway only: the Dijkstra UTXO sum has no such constructor, so a Dijkstra-major
   * rejection stays text-only. Carries every offending account, in {@code Set} order.
   */
  record WrongNetworkWithdrawal(int network, List<byte[]> rewardAccounts)
      implements ConwayApplyTxErr {
    public WrongNetworkWithdrawal {
      rewardAccounts = copyHashes(rewardAccounts);
    }
  }

  /**
   * {@code WrongNetworkInTxBody} (UTXO Sum 16; Dijkstra Sum 15) — the body's declared {@code
   * network_id} differs from the node's. A {@code Mismatch RelEQ Network}: Conway writes it {@code
   * ToGroup (swapMismatch mm)} → {@code [16, expected, supplied]}; Dijkstra writes {@code To mm} →
   * {@code [15, [supplied, expected]]}.
   */
  record WrongNetworkInTxBody(int expected, int supplied) implements ConwayApplyTxErr {}

  /**
   * {@code ConwayGovPredFailure.ProposalReturnAccountDoesNotExist} (GOV Sum 16, also Dijkstra) — a
   * proposal's deposit-return account is not a registered account. Wire {@code [16,
   * AccountAddress]} under the {@code ConwayGovFailure} wrapper.
   */
  record ProposalReturnAccountDoesNotExist(byte[] rewardAccount) implements ConwayApplyTxErr {
    public ProposalReturnAccountDoesNotExist {
      rewardAccount = rewardAccount.clone();
    }

    @Override
    public byte[] rewardAccount() {
      return rewardAccount.clone();
    }
  }

  /**
   * {@code ConwayGovPredFailure.ProposalDepositIncorrect} (LEDGER {@code ConwayGovFailure}=3 → GOV
   * Sum 4) — a governance proposal's deposit does not match the protocol-required amount. A {@code
   * Mismatch RelEQ Coin} encoded {@code ToGroup} (no swap) → {@code [provided, required]}. Maps to
   * 3155 {@code {providedDeposit, expectedDeposit}} (both {@code Value<AdaOnly>}). The first
   * LEDGER- level (non-UTXOW) failure bean decodes — entry point for the GOV sub-tree.
   */
  record GovernanceProposalDepositMismatch(long provided, long required)
      implements ConwayApplyTxErr {}

  /**
   * {@code OutputTooBigUTxO} (UTXO Sum 11) — one or more outputs serialize to an excessively large
   * value. Carries a {@code NonEmpty (Int, Int, TxOut)}; bean keeps just the rendering-relevant
   * part of each output (its address + MaryValue, decoded from the Babbage-style TxOut map keys
   * 0/1). Maps to 3120 {@code {excessivelyLargeOutputs:[TransactionOutput]}}.
   */
  record OutputTooBig(List<Output> outputs) implements ConwayApplyTxErr {
    public OutputTooBig {
      outputs = List.copyOf(outputs);
    }

    /**
     * The address + value of one too-large output (the fields Ogmios's TransactionOutput needs).
     */
    public record Output(
        byte[] address, long coin, MultiAsset assets, long actualSize, long maxValueSize) {
      public Output {
        address = address.clone();
      }

      /** An output without a measured size (the size/limit Ints read back as zero). */
      public Output(byte[] address, long coin, MultiAsset assets) {
        this(address, coin, assets, 0, 0);
      }
    }
  }

  /**
   * {@code BabbageOutputTooSmallUTxO} (UTXO Sum 21) — outputs below the minimum-ada (min-UTxO)
   * value. Carries a {@code NonEmpty (TxOut, Coin)} (the output + its minimum required value). Maps
   * to 3125 {@code {insufficientlyFundedOutputs:[{output, minimumRequiredValue}]}}.
   */
  record BabbageOutputTooSmall(List<Entry> entries) implements ConwayApplyTxErr {
    public BabbageOutputTooSmall {
      entries = List.copyOf(entries);
    }

    /** One underfunded output + its minimum required ada value. */
    public record Entry(OutputTooBig.Output output, long minimumRequired) {}
  }

  /**
   * {@code BabbageNonDisjointRefInputs} (UTXO Sum 22) — TxIns that appear in both the spend-inputs
   * and the reference-inputs of the transaction. A {@code NonEmpty TxIn} (a plain list, no set
   * tag). Carries the conflicting inputs directly. Maps to 3164 {@code {conflictingReferences}}.
   */
  record BabbageNonDisjointRefInputs(List<Transaction.Input> inputs) implements ConwayApplyTxErr {
    public BabbageNonDisjointRefInputs {
      inputs = List.copyOf(inputs);
    }
  }

  /**
   * {@code ConwayLedgerPredFailure.ConwayWdrlNotDelegatedToDRep} (LEDGER Sum 4) — withdrawals from
   * staking credentials that are not delegated to a DRep. Carries a {@code NonEmpty (KeyHash
   * Staking)} (28-byte key hashes) directly. Maps to 3150 {@code {marginalizedCredentials}}.
   */
  record WithdrawalsNotDelegatedToDRep(List<byte[]> stakeKeyHashes) implements ConwayApplyTxErr {
    public WithdrawalsNotDelegatedToDRep {
      stakeKeyHashes = copyHashes(stakeKeyHashes);
    }
  }

  /**
   * {@code ConwayGovPredFailure.ConflictingCommitteeUpdate} (LEDGER {@code ConwayGovFailure}=3 →
   * GOV Sum 6) — committee credentials named both as members to add and to remove. Carries a {@code
   * Set Credential}. Maps to 3156 {@code {conflictingMembers:[{id, from}]}}.
   */
  record ConflictingCommitteeUpdate(List<Cred> members) implements ConwayApplyTxErr {
    public ConflictingCommitteeUpdate {
      members = List.copyOf(members);
    }
  }

  /**
   * A Conway {@code Credential}: {@code kind} 0 = {@code KeyHashObj} (Ogmios {@code from:
   * "verificationKey"}), 1 = {@code ScriptHashObj} ({@code from: "script"}); {@code hash} is the
   * 28-byte credential hash. (Verified vs cardano-ledger-core {@code Credential} EncCBOR.)
   */
  record Cred(int kind, byte[] hash) {
    public Cred {
      hash = hash.clone();
    }
  }

  // ── GOVCERT failures (CERTS(2)→CertFailure(1)→GovCertFailure(3)→tag), each a single Credential
  // ──

  /**
   * {@code ConwayDRepAlreadyRegistered} (GOVCERT Sum 0) — a DRep credential is already registered.
   */
  record DRepAlreadyRegistered(Cred drep) implements ConwayApplyTxErr {}

  /** {@code ConwayDRepNotRegistered} (GOVCERT Sum 1) — a DRep credential is not registered. */
  record DRepNotRegistered(Cred drep) implements ConwayApplyTxErr {}

  /**
   * {@code ConwayCommitteeIsUnknown} (GOVCERT Sum 5) — an unknown constitutional-committee member.
   */
  record UnknownCommitteeMember(Cred member) implements ConwayApplyTxErr {}

  /**
   * {@code ConwayCommitteeHasPreviouslyResigned} (GOVCERT Sum 3) — a member who already resigned.
   */
  record CommitteeHasPreviouslyResigned(Cred member) implements ConwayApplyTxErr {}

  /**
   * {@code ConwayGovPredFailure.UnelectedCommitteeVoters} (GOV Sum 18, from protocol major 11) —
   * votes by committee hot credentials that are not authorised hot credentials of an elected
   * member. A {@code NonEmpty (Credential HotCommitteeRole)}, wire-encoded as a plain list (not a
   * tagged set) in {@code Set} order: a script before a key hash, then the hash bytes.
   * cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Gov.hs:220, 302-303, 478-481}.
   */
  record UnelectedCommitteeVoters(List<Cred> hotCredentials) implements ConwayApplyTxErr {
    public UnelectedCommitteeVoters {
      hotCredentials = List.copyOf(hotCredentials);
    }
  }

  /**
   * {@code ConwayLedgerPredFailure.ConwayMempoolFailure Text} (LEDGER Sum 7) — a refusal of the
   * MEMPOOL rule that wraps LEDGER, not of a block's LEDGER rule (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Rules/Ledger.hs:129, 254, 273}, {@code Conway/Rules/Mempool.hs:126-140}; the
   * relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :145, 267, 286}, {@code Mempool.hs:
   * 120-134}). bean raises it for one policy: below protocol major 11 an unelected committee voter
   * is refused by the mempool alone ({@link #UNELECTED_VOTERS_PREFIX}); a block carrying the vote
   * is valid. A consumer that judges LEDGER semantics (the reference harness) drops it with {@link
   * #isUnelectedVotersPolicy}.
   *
   * @param text the failure text, as upstream's {@code Text} field
   */
  record MempoolFailure(String text) implements ConwayApplyTxErr {
    /** The text upstream prefixes to the unelected-voters refusal ({@code Mempool.hs:131}). */
    public static final String UNELECTED_VOTERS_PREFIX =
        "Unelected committee members are not allowed to cast votes: ";

    /** The text of the MEMPOOL rule's duplicate guard ({@code Mempool.hs:121-123}; CN78). */
    public static final String ALL_INPUTS_SPENT =
        "All inputs are spent. Transaction has probably already been included";

    public MempoolFailure {
      java.util.Objects.requireNonNull(text, "text");
    }

    /** Whether this is the mempool-only refusal of unelected committee voters (major &lt;= 10). */
    public boolean isUnelectedVotersPolicy() {
      return text.startsWith(UNELECTED_VOTERS_PREFIX);
    }
  }

  /**
   * {@code ConwayGovPredFailure.GovActionsDoNotExist} (LEDGER {@code ConwayGovFailure}=3 → GOV Sum
   * 0) — references to governance actions that do not exist. A {@code NonEmpty GovActionId} (each
   * {@code [txId, index]}, like a TxIn). Maps to 3138 {@code
   * {unknownProposals:[GovernanceProposalReference]}}.
   */
  record GovActionsDoNotExist(List<Transaction.Input> govActions) implements ConwayApplyTxErr {
    public GovActionsDoNotExist {
      govActions = List.copyOf(govActions);
    }
  }

  /**
   * {@code ConwayDRepIncorrectDeposit} (GOVCERT Sum 2) — a DRep-registration deposit that does not
   * match the required amount. A {@code Mismatch Coin} encoded {@code ToGroup} (no swap) → wire
   * {@code [provided, expected]}. Maps to 3151 {@code {providedDeposit, expectedDeposit}}.
   */
  record DRepIncorrectDeposit(long provided, long expected) implements ConwayApplyTxErr {}

  /**
   * A Conway governance {@code Voter} {@code [tag, hash]}: tag 0/1 = {@code CommitteeVoter}
   * key/script, 2/3 = {@code DRepVoter} key/script, 4 = {@code StakePoolVoter} (key hash, no
   * key/script distinction). (Verified vs cardano-ledger Procedures {@code Voter} dec/encCBOR.)
   */
  record Voter(int tag, byte[] hash) {
    public Voter {
      hash = hash.clone();
    }
  }

  /**
   * {@code ConwayGovPredFailure.VotersDoNotExist} (GOV Sum 14) — votes from voters that do not
   * exist. A {@code NonEmpty Voter}. Maps to 3167 {@code {unknownVoters:[GovernanceVoter]}}.
   */
  record VotersDoNotExist(List<Voter> voters) implements ConwayApplyTxErr {
    public VotersDoNotExist {
      voters = List.copyOf(voters);
    }
  }

  /** One {@code (Voter, GovActionId)} pair — a vote cast by {@code voter} on {@code proposal}. */
  record VoterVote(Voter voter, Transaction.Input proposal) {}

  /**
   * {@code ConwayGovPredFailure.DisallowedVoters} (GOV Sum 5) — votes that the voter is not allowed
   * to cast. A {@code NonEmpty (Voter, GovActionId)}. Maps to 3137 {@code
   * {unauthorizedVotes:[{proposal, voter}]}}.
   */
  record DisallowedVoters(List<VoterVote> votes) implements ConwayApplyTxErr {
    public DisallowedVoters {
      votes = List.copyOf(votes);
    }
  }

  /**
   * {@code ConwayGovPredFailure.VotingOnExpiredGovAction} (GOV Sum 9) — votes cast on governance
   * actions that have already expired. A {@code NonEmpty (Voter, GovActionId)} (same shape as
   * {@link DisallowedVoters}). Maps to 3160 {@code {invalidVotes:[{proposal, voter}]}}.
   */
  record VotingOnExpiredActions(List<VoterVote> votes) implements ConwayApplyTxErr {
    public VotingOnExpiredActions {
      votes = List.copyOf(votes);
    }
  }

  /**
   * {@code ConwayLedgerPredFailure.ConwayTxRefScriptsSizeTooBig} (LEDGER Sum 6) — the transaction's
   * total reference-script size exceeds the protocol maximum. A {@code Mismatch RelLTEQ Int}
   * encoded {@code ToGroup} (no swap) → wire {@code [measured, max]}. Maps to 3166 {@code
   * {measuredReferenceScriptsSize, maximumReferenceScriptsSize}}.
   */
  record RefScriptsSizeTooBig(long measured, long max) implements ConwayApplyTxErr {}

  // ── DELEG failures (CERTS(2)→CertFailure(1)→DelegFailure(1)→tag); ConwayDelegPredFailure ──

  /** {@code StakeKeyRegisteredDELEG} (DELEG Sum 2) — a stake credential is already registered. */
  record StakeKeyAlreadyRegistered(Cred cred) implements ConwayApplyTxErr {}

  /** {@code StakeKeyNotRegisteredDELEG} (DELEG Sum 3) — a stake credential is not registered. */
  record StakeKeyNotRegistered(Cred cred) implements ConwayApplyTxErr {}

  /**
   * {@code StakeKeyHasNonZeroAccountBalanceDELEG} (DELEG Sum 4) — deregistering a stake credential
   * whose reward account still holds a non-zero {@code balance}. Maps to 3147.
   */
  record StakeKeyNonZeroBalance(long balance) implements ConwayApplyTxErr {}

  /**
   * {@code DelegateeStakePoolNotRegisteredDELEG} (DELEG Sum 6) — delegating to a stake pool that is
   * not registered. Carries the pool's 28-byte key hash (rendered as a Bech32 {@code pool1…} id).
   */
  record DelegateeStakePoolNotRegistered(byte[] poolKeyHash) implements ConwayApplyTxErr {
    public DelegateeStakePoolNotRegistered {
      poolKeyHash = poolKeyHash.clone();
    }
  }

  /**
   * {@code DepositIncorrectDELEG} (DELEG Sum 7) — a stake-credential registration deposit that does
   * not match the required amount. A {@code Mismatch Coin} ({@code ToGroup} → {@code [provided,
   * expected]}). Maps to 3151 {@code {providedDeposit, expectedDeposit}}.
   */
  record DelegDepositMismatch(long provided, long expected) implements ConwayApplyTxErr {}

  // ── POOL failures (CERTS(2)→CertFailure(1)→PoolFailure(2)→tag); ShelleyPoolPredFailure ──

  /**
   * {@code StakePoolNotRegisteredOnKeyPOOL} (POOL Sum 0) — a certificate references a stake pool
   * whose key is not registered. Carries the pool's 28-byte key hash (Bech32 {@code pool1…} id).
   * Maps to 3140 {@code {unknownStakePool}}.
   */
  record PoolNotRegistered(byte[] poolKeyHash) implements ConwayApplyTxErr {
    public PoolNotRegistered {
      poolKeyHash = poolKeyHash.clone();
    }
  }

  /**
   * {@code StakePoolCostTooLowPOOL} (POOL Sum 3) — a pool registration declares a cost below the
   * protocol minimum. A {@code Mismatch Coin} ({@code ToGroup} → {@code [declared, minimum]}). Maps
   * to 3143 {@code {declaredStakePoolCost, minimumStakePoolCost}}.
   */
  record StakePoolCostTooLow(long declared, long minimum) implements ConwayApplyTxErr {}

  /**
   * {@code StakePoolRetirementWrongEpochPOOL} (POOL Sum 1) — a pool retirement names an epoch
   * outside the valid window. Two coupled {@code Mismatch}es over the declared epoch; the wire
   * carries {@code [currentEpoch, declaredEpoch, firstInvalidEpoch]} (gtExpected, ltSupplied,
   * ltExpected). Maps to 3142 {@code {currentEpoch, declaredEpoch, firstInvalidEpoch}}. Despite the
   * Ogmios name, {@code firstInvalidEpoch} is upstream's {@code limitEpoch = currentEpoch + eMax}:
   * the LAST epoch a retirement may name ({@code Shelley/Rules/Pool.hs:309-321}, HC27).
   */
  record StakePoolRetirementWrongEpoch(
      long currentEpoch, long declaredEpoch, long firstInvalidEpoch) implements ConwayApplyTxErr {}

  /**
   * {@code PoolMedataHashTooBig} (POOL Sum 5) — a pool's metadata hash exceeds the allowed size.
   * Carries the pool's 28-byte key hash and the computed size. Maps to 3144 {@code
   * {infringingStakePool, computedMetadataHashSize}}.
   */
  record PoolMetadataHashTooBig(byte[] poolKeyHash, long computedSize) implements ConwayApplyTxErr {
    public PoolMetadataHashTooBig {
      poolKeyHash = poolKeyHash.clone();
    }
  }

  /**
   * {@code DelegateeDRepNotRegisteredDELEG} (DELEG Sum 5) — delegating to a DRep that is not
   * registered. Carries the DRep credential. Maps to 3153 {@code {unknownDelegateRepresentative}}.
   */
  record DelegateeDRepNotRegistered(Cred drep) implements ConwayApplyTxErr {}

  /**
   * {@code WrongNetworkPOOL} (POOL Sum 4) — a pool registration declares a network id different
   * from the node's. Wire {@code [4, expectedNetId, suppliedNetId, poolKeyHash]}. Maps to 3124
   * (network mismatch) with {@code discriminatedType: "stakePoolCertificate"}.
   */
  record WrongNetworkPool(long expectedNetId, long suppliedNetId, byte[] poolKeyHash)
      implements ConwayApplyTxErr {
    public WrongNetworkPool {
      poolKeyHash = poolKeyHash.clone();
    }
  }

  /**
   * {@code ConwayGovPredFailure.ProposalProcedureNetworkIdMismatch} (GOV Sum 2) — a governance
   * proposal's return account is on the wrong network. Wire {@code [2, rewardAccount,
   * expectedNet]}. Maps to 3124 with {@code discriminatedType: "rewardAccount"}.
   */
  record ProposalNetworkMismatch(byte[] rewardAccount, long expectedNetwork)
      implements ConwayApplyTxErr {
    public ProposalNetworkMismatch {
      rewardAccount = rewardAccount.clone();
    }
  }

  /**
   * {@code ConwayGovPredFailure.TreasuryWithdrawalsNetworkIdMismatch} (GOV Sum 3) — treasury
   * withdrawal accounts on the wrong network. Wire {@code [3, NonEmptySet rewardAccount,
   * expectedNet]}. Maps to 3124 with {@code discriminatedType: "rewardAccount"}.
   */
  record TreasuryWithdrawalNetworkMismatch(List<byte[]> rewardAccounts, long expectedNetwork)
      implements ConwayApplyTxErr {
    public TreasuryWithdrawalNetworkMismatch {
      rewardAccounts = copyHashes(rewardAccounts);
    }
  }

  /**
   * {@code ConwayGovPredFailure.ZeroTreasuryWithdrawals} (GOV Sum 15) — a proposal whose treasury
   * withdrawals sum to zero. The wire form is {@code [15, govAction]} (cardano-ledger {@code
   * Gov.hs:291}), the offending {@code TreasuryWithdrawals} action, so the record keeps its reward
   * accounts and guardrail script hash (CN33). A zero total means every coin is zero, so no
   * amounts are kept. Ogmios 3168 ({@code EmptyTreasuryWithdrawal}) needs no data. The no-argument
   * form (no accounts) is for callers that only name the failure type.
   */
  record ZeroTreasuryWithdrawals(List<byte[]> rewardAccounts, Optional<byte[]> guardrailScriptHash)
      implements ConwayApplyTxErr {
    public ZeroTreasuryWithdrawals {
      rewardAccounts = copyHashes(rewardAccounts);
      guardrailScriptHash = guardrailScriptHash.map(byte[]::clone);
    }

    public ZeroTreasuryWithdrawals() {
      this(List.of(), Optional.empty());
    }
  }

  /**
   * {@code ConwayGovPredFailure.TreasuryWithdrawalReturnAccountsDoNotExist} (GOV Sum 17) — a
   * treasury-withdrawal proposal pays accounts that are not registered after CERTS. A {@code
   * NonEmpty AccountAddress}, in the order of upstream's {@code Map.keys}; wire {@code [17,
   * [account...]]} (cardano-ledger {@code a8202cd7f3} {@code Rules/Gov.hs:215, 254, 296}).
   */
  record TreasuryWithdrawalReturnAccountsDoNotExist(List<byte[]> rewardAccounts)
      implements ConwayApplyTxErr {
    public TreasuryWithdrawalReturnAccountsDoNotExist {
      rewardAccounts = copyHashes(rewardAccounts);
    }
  }

  /**
   * {@code ConwayGovPredFailure.DisallowedProposalDuringBootstrap} (GOV Sum 12) — a non-allowed
   * proposal type during the bootstrap phase. Maps to 3165 ({@code UnauthorizedGovernanceAction}).
   * {@code proposal} is the refused {@code ProposalProcedure} as the stock node encodes it ({@link
   * ConwayEncoders#proposalProcedure}); the envelope carries it, as upstream's does ({@code
   * Conway/Rules/Gov.hs:285-286} at {@code a8202cd7f3}). Empty only when decoded from an envelope
   * without it.
   */
  record DisallowedProposalDuringBootstrap(byte[] proposal) implements ConwayApplyTxErr {
    public DisallowedProposalDuringBootstrap {
      proposal = proposal.clone();
    }

    @Override
    public byte[] proposal() {
      return proposal.clone();
    }
  }

  /**
   * {@code ConwayLedgerPredFailure.ConwayTreasuryValueMismatch} (LEDGER Sum 5) — the transaction's
   * declared current-treasury value does not match the ledger's. A {@code Mismatch Coin} encoded
   * {@code ToGroup (swapMismatch mm)} (swaps, like {@code FeeTooSmall}) → wire {@code [computed,
   * provided]}. Maps to 3158 {@code {computedWithdrawal, providedWithdrawal}} (the sole treasury
   * mismatch code).
   */
  record TreasuryValueMismatch(long computed, long provided) implements ConwayApplyTxErr {}

  /**
   * {@code MissingRequiredDatums} (UTXOW Sum 11) — required Plutus datums are not supplied. Carries
   * two {@code Set DataHash}es ({@code To missing !> To received}). Maps to 3111 {@code
   * {missingDatums}} (the missing set; received is kept for round-trip).
   */
  record MissingRequiredDatums(List<byte[]> missing, List<byte[]> received)
      implements ConwayApplyTxErr {
    public MissingRequiredDatums {
      missing = copyHashes(missing);
      received = copyHashes(received);
    }
  }

  /**
   * {@code NotAllowedSupplementalDatums} (UTXOW Sum 12) — supplemental datums the tx is not allowed
   * to supply. Two {@code Set DataHash}es. Maps to 3112 {@code {extraneousDatums}} (the not-allowed
   * set).
   */
  record NotAllowedSupplementalDatums(List<byte[]> notAllowed, List<byte[]> allowed)
      implements ConwayApplyTxErr {
    public NotAllowedSupplementalDatums {
      notAllowed = copyHashes(notAllowed);
      allowed = copyHashes(allowed);
    }
  }

  /**
   * {@code VRFKeyHashAlreadyRegistered} (POOL Sum 6) — a pool registration reuses a VRF key already
   * registered to another pool. Carries the pool's key hash and the 32-byte VRF key hash. Maps to
   * 3170 {@code {poolId, alreadyRegisteredVrfKey}}.
   */
  record StakePoolVrfKeyAlreadyRegistered(byte[] poolKeyHash, byte[] vrfKeyHash)
      implements ConwayApplyTxErr {
    public StakePoolVrfKeyAlreadyRegistered {
      poolKeyHash = poolKeyHash.clone();
      vrfKeyHash = vrfKeyHash.clone();
    }
  }

  /**
   * {@code DijkstraPoolPredFailure.BlsKeyInvalidProofOfPossession} (POOL Sum 7, rc-2026w41 only:
   * cardano-ledger {@code 505fa722}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/
   * Pool.hs:92-96}) — a pool registration's {@code bls_key} carries a proof of possession that does
   * not verify against its key ({@code :252-261}). Carries the pool's 28-byte key hash and the
   * registered {@code BlsKey}; sizes are the generation's (96/48 below W49, 192/96 at W49,
   * cardano-ledger #6290).
   *
   * <p>It exists only in the Dijkstra POOL failure type, so it has no Shelley POOL encoding; {@link
   * HardForkApplyTxErrCodec#encodePoolFailure} writes it under {@link LeiosPrototype#W42}, with W49
   * sizes at {@link LeiosPrototype#W49}.
   */
  record BlsKeyInvalidProofOfPossession(
      byte[] poolKeyHash, byte[] blsPubKey, byte[] possessionProof) implements ConwayApplyTxErr {
    public BlsKeyInvalidProofOfPossession {
      poolKeyHash = poolKeyHash.clone();
      blsPubKey = blsPubKey.clone();
      possessionProof = possessionProof.clone();
    }
  }

  /**
   * {@code DijkstraPoolPredFailure.BlsKeyAlreadyRegistered} (POOL Sum 8, cardano-ledger pin {@code
   * cf400247}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:78-81}) — a pool
   * registration reuses a BLS public key another pool already uses through its active or future
   * parameters. Only the public key counts ({@code hashBlsKey}), so a different proof does not get
   * around the check. Carries the pool's 28-byte key hash and the registered {@code BlsKey}; sizes
   * are the generation's (96/48 below W49, 192/96 at W49).
   *
   * <p>It exists only in the Dijkstra POOL failure type, so it has no Shelley POOL encoding; {@link
   * HardForkApplyTxErrCodec#encodePoolFailure} writes it under {@link LeiosPrototype#W42}, with W49
   * sizes at {@link LeiosPrototype#W49}.
   */
  record BlsKeyAlreadyRegistered(byte[] poolKeyHash, byte[] blsPubKey, byte[] possessionProof)
      implements ConwayApplyTxErr {
    public BlsKeyAlreadyRegistered {
      poolKeyHash = poolKeyHash.clone();
      blsPubKey = blsPubKey.clone();
      possessionProof = possessionProof.clone();
    }
  }

  /**
   * {@code TooManyCollateralInputs} (UTXO Sum 18) — more collateral inputs than the protocol
   * allows. A {@code Mismatch Word16} serialised in reverse → wire {@code [maximum, counted]}. Maps
   * to 3131 {@code {maximumCollateralInputs, countedCollateralInputs}}.
   */
  record TooManyCollateralInputs(long maximum, long counted) implements ConwayApplyTxErr {}

  /**
   * {@code OutputBootAddrAttrsTooBig} (UTXO Sum 10) — Byron bootstrap-address outputs whose
   * attributes exceed the size limit. A {@code NonEmpty (TxOut era)} (plain list). Maps to 3126
   * {@code {bootstrapOutputs}}.
   */
  record BootstrapAddrAttrsTooBig(List<OutputTooBig.Output> outputs) implements ConwayApplyTxErr {
    public BootstrapAddrAttrsTooBig {
      outputs = List.copyOf(outputs);
    }
  }

  /**
   * A Conway {@code PlutusPurpose AsIx} redeemer pointer {@code [tag, index]}: tag 0=Spending, 1=
   * Minting, 2=Certifying, 3=Rewarding, 4=Voting, 5=Proposing (Ogmios {@code spend/mint/publish/
   * withdraw/vote/propose}). (Verified vs cardano-ledger Conway {@code Scripts.hs} EncCBORGroup.)
   */
  record RedeemerPointer(int purpose, long index) {}

  /**
   * {@code ExtraRedeemers} (UTXOW Sum 15) — redeemers the transaction supplies but does not need. A
   * {@code NonEmpty (PlutusPurpose AsIx)} (plain list). Maps to 3110 {@code {extraneousRedeemers}}.
   */
  record ExtraneousRedeemers(List<RedeemerPointer> pointers) implements ConwayApplyTxErr {
    public ExtraneousRedeemers {
      pointers = List.copyOf(pointers);
    }
  }

  /**
   * {@code PPViewHashesDontMatch} (UTXOW Sum 13) — the tx's script-integrity (PParams-view) hash
   * does not match the computed one. A {@code Mismatch (StrictMaybe ScriptIntegrityHash)} ({@code
   * ToGroup}, no swap) → wire {@code [providedMaybe, computedMaybe]}. Each side is nullable ({@code
   * StrictMaybe}: {@code []}/{@code [hash]}). Maps to 3113 {@code {providedScriptIntegrity,
   * computedScriptIntegrity}}.
   *
   * <p>CN104: from protocol major 11 on the reference selects {@code ScriptIntegrityHashMismatch}
   * (UTXOW Sum 18, {@code To mismatch !> To expectedOriginalBytes}) instead (Alonzo {@code
   * Utxow.hs:294-298}); {@code sum18} selects that wire form and {@code expectedOriginalBytes} is
   * the computed integrity's serialised preimage ({@code null} = {@code SNothing}).
   */
  record ScriptIntegrityHashMismatch(
      byte[] provided, byte[] computed, boolean sum18, byte[] expectedOriginalBytes)
      implements ConwayApplyTxErr {
    public ScriptIntegrityHashMismatch {
      provided = provided == null ? null : provided.clone();
      computed = computed == null ? null : computed.clone();
      expectedOriginalBytes =
          expectedOriginalBytes == null ? null : expectedOriginalBytes.clone();
    }

    /** The pre-protocol-11 form: {@code PPViewHashesDontMatch}, Sum 13. */
    public ScriptIntegrityHashMismatch(byte[] provided, byte[] computed) {
      this(provided, computed, false, null);
    }
  }


  /**
   * {@code ScriptsNotPaidUTxO} (UTXO Sum 13) — collateral inputs that are locked by a script (so
   * unsuitable as collateral). Carries a {@code UTxO} (a {@code Map TxIn TxOut}). Maps to 3129
   * {@code {unsuitableCollateralInputs}} (the input references).
   */
  record ScriptsNotPaidUtxo(List<CollateralEntry> entries) implements ConwayApplyTxErr {
    public ScriptsNotPaidUtxo {
      entries = List.copyOf(entries);
    }
  }

  /** One {@code UTxO} entry — a {@code TxIn} and its {@code TxOut}. */
  record CollateralEntry(Transaction.Input input, OutputTooBig.Output output) {}

  /**
   * {@code MissingRedeemers} (UTXOW Sum 10) — Plutus scripts whose redeemers are missing. Carries a
   * {@code NonEmpty (PlutusPurpose AsItem, ScriptHash)}. bean models the common <b>spending</b>
   * purpose (item = {@code TxIn}); the decoder falls back (returns empty) for the richer
   * certifying/proposing purposes whose {@code AsItem} is a full TxCert/ProposalProcedure. Maps to
   * 3109 {@code {missingRedeemers:[ScriptPurpose]}}.
   */
  record MissingRedeemers(List<SpendRedeemer> redeemers) implements ConwayApplyTxErr {
    public MissingRedeemers {
      redeemers = List.copyOf(redeemers);
    }
  }

  /**
   * A missing-redeemer entry: {@code (PlutusPurpose AsItem, ScriptHash)} (CN89/CN103). {@code
   * purposeTag} is the {@code PlutusPurpose} constructor tag (0 Spending, 1 Minting, 2 Certifying, 3
   * Rewarding, 4 Voting, 5 Proposing) and {@code rawItem} the CBOR of the purpose's {@code AsItem}
   * value (TxIn, PolicyID, TxCert, RewardAccount, Voter, ProposalProcedure). A spending entry keeps
   * its {@code TxIn} in {@code input} (and {@code rawItem} null); every other purpose has a null
   * {@code input} and the verbatim item in {@code rawItem}.
   */
  record SpendRedeemer(
      Transaction.Input input, byte[] scriptHash, int purposeTag, byte[] rawItem) {
    public SpendRedeemer {
      scriptHash = scriptHash.clone();
      rawItem = rawItem == null ? null : rawItem.clone();
    }

    /** A spending-purpose entry (the original shape): the spent {@code TxIn} + script hash. */
    public SpendRedeemer(Transaction.Input input, byte[] scriptHash) {
      this(input, scriptHash, 0, null);
    }

    /** A non-spending entry carrying its verbatim {@code AsItem} CBOR. */
    public static SpendRedeemer ofItem(int purposeTag, byte[] rawItem, byte[] scriptHash) {
      return new SpendRedeemer(null, scriptHash, purposeTag, rawItem);
    }
  }

  /**
   * {@code ConwayGovPredFailure.InvalidPrevGovActionId} (GOV Sum 8) — a proposal whose
   * previous-action id is invalid or missing. Carries the offending {@code ProposalProcedure}; bean
   * keeps its governance-action kind (a tag) and its {@code Anchor} metadata (the decoder skips the
   * deposit/return-address/action-body). {@code govActionType}: 0=protocolParametersUpdate, 1=
   * hardForkInitiation, 4=constitutionalCommittee, 5=constitution. Maps to 3159 {@code
   * {invalidOrMissingPreviousProposals:[{metadata, type}]}}.
   */
  record InvalidPrevGovActionId(int govActionType, String anchorUrl, byte[] anchorHash)
      implements ConwayApplyTxErr {
    public InvalidPrevGovActionId {
      anchorHash = anchorHash.clone();
    }
  }

  /**
   * {@code CollectError.NoCostModel} — Plutus scripts run but no cost model is available for their
   * language. Nested UTXOW(1) → UtxoFailure(0) → UtxosFailure(0) → CollectErrors(1) → {@code
   * NoCostModel(2) Language}; the decoder collects the {@code NoCostModel} languages and skips the
   * other {@code CollectError}s. {@code languages}: 0=PlutusV1 … 3=PlutusV4. Maps to 3115 {@code
   * {missingCostModels}}.
   */
  record MissingCostModels(List<Integer> languages) implements ConwayApplyTxErr {
    public MissingCostModels {
      languages = List.copyOf(languages);
    }
  }

  /**
   * {@code CollectError.BadTranslation} — a Plutus script's arguments cannot be translated into its
   * {@code ScriptContext}, so script collection fails before any script runs. Nested UTXOW(1) →
   * UtxoFailure(0) → UtxosFailure(0) → CollectErrors(1) → {@code [3, contextError]} (cardano-ledger
   * {@code a8202cd7f3} {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Context.hs:431},
   * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:120}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code Alonzo/Plutus/Evaluate.hs:106}, {@code
   * Conway/Rules/Utxos.hs:139}). Upstream reports the first script whose translation fails, alone
   * ({@code scriptsWithContextFromLedgerTxInfoWithResult}'s {@code merge}, {@code
   * Alonzo/Plutus/Evaluate.hs:141-185} at the pin).
   *
   * <p>{@code contextError} is the era's {@code ContextError} value as upstream encodes it, for the
   * Conway PlutusV1/V2 guard {@code [11, coin]}, {@code [12, voting_procedures]}, {@code [13,
   * proposal_procedures]} or {@code [14, coin]} ({@code Conway/TxInfo.hs:255-262} at the pin,
   * {@code :239-246} at the relays); {@link HardForkApplyTxErrCodec#plutusV1V2ContextError} builds
   * it.
   */
  record BadTranslation(byte[] contextError) implements ConwayApplyTxErr {
    public BadTranslation {
      contextError = contextError.clone();
    }

    @Override
    public byte[] contextError() {
      return contextError.clone();
    }
  }

  /**
   * {@code AlonzoUtxosPredFailure.ValidationTagMismatch} (UTXOS Sum 0) — the transaction's {@code
   * is_valid} tag disagrees with what phase-2 evaluation found. This is the <b>only</b> ledger
   * verdict for "a Plutus script failed": the UTXOS rule does not reject scripts as such, it
   * rejects the <em>claim</em> the submitter made about them. Nested UTXOW(1) → UtxoFailure(0) →
   * UtxosFailure(0) → {@code [0, IsPhase2Valid, TagMismatchDescription]} (cardano-ledger a8202cd7,
   * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:118} and {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:210-215, 259-301}).
   *
   * <p>{@code declaredValid} is the tag carried <em>on the transaction</em> ({@code tx ^.
   * isPhase2ValidTxL}), encoded as a CBOR bool ({@code EncCBOR IsPhase2Valid = encCBOR .
   * isPhase2Valid}).
   *
   * <p>{@code failures} is upstream's {@code TagMismatchDescription}, whose two constructors are in
   * bijection with this list because upstream's is a {@code NonEmpty} and so can never be empty:
   * <b>non-empty</b> ⇒ {@code FailedUnexpectedly} (Sum 1, the submitter claimed valid and a script
   * failed — every mempool phase-2 rejection), <b>empty</b> ⇒ {@code PassedUnexpectedly} (Sum 0,
   * the submitter claimed invalid and every script passed).
   */
  record ValidationTagMismatch(boolean declaredValid, List<PlutusFailure> failures)
      implements ConwayApplyTxErr {
    public ValidationTagMismatch {
      failures = List.copyOf(failures);
    }
  }

  /**
   * {@code FailureDescription.PlutusFailure} — one failing script inside a {@link
   * ValidationTagMismatch}. Wire {@code [1, description, reconstructionDetail]} (Sum tag 1, not 0:
   * upstream preserved the numbering of a removed constructor to keep the node-to-client protocol
   * stable).
   *
   * <p>{@code description} is free-form diagnostic text. Upstream builds it from the Haskell
   * evaluator ({@code explainPlutusEvaluationError}: the base64 script, its hash, the Plutus error,
   * the protocol version and the pretty-printed arguments); bean supplies its own evaluator's
   * message for the same redeemer. The field is not a semantic payload — cardano-cli renders it
   * verbatim and the ledger's own {@code ToJSON} drops {@code reconstructionDetail} entirely.
   *
   * <p>{@code reconstructionDetail} is upstream's base64 of a serialised {@code PlutusWithContext}
   * — a Haskell-side replay blob. bean has no {@code PlutusWithContext} to serialise, so it emits
   * an empty byte string: a well-formed, decodable "no replay blob supplied" rather than a
   * fabricated one.
   */
  record PlutusFailure(String description, byte[] reconstructionDetail) {
    public PlutusFailure {
      reconstructionDetail = reconstructionDetail.clone();
    }

    @Override
    public byte[] reconstructionDetail() {
      return reconstructionDetail.clone();
    }
  }

  /**
   * {@code ConwayGovPredFailure.ProposalCantFollow} (GOV Sum 10) — a hard-fork-initiation proposal
   * whose protocol version does not follow the current one. Wire {@code To prevgaid !> ToGroup mm}:
   * {@code [10, StrictMaybe GovActionId, proposedVer, currentVer]} (the {@code Mismatch ProtVer}
   * inlines as {@code [supplied=proposed, expected=current]}, each {@code [major, minor]}). The
   * {@code prevAction} is preserved for round-trip but not rendered. Maps to 3162 {@code
   * {proposedVersion, currentVersion}}.
   */
  record ProposalCantFollow(
      Transaction.Input prevAction, // nullable (StrictMaybe)
      long proposedMajor,
      java.math.BigInteger proposedMinor,
      long currentMajor,
      java.math.BigInteger currentMinor)
      implements ConwayApplyTxErr {

    /** Minors that fit an unsigned {@code long}; the minor is a {@code Natural}, held exactly. */
    public ProposalCantFollow(
        Transaction.Input prevAction,
        long proposedMajor,
        long proposedMinor,
        long currentMajor,
        long currentMinor) {
      this(
          prevAction,
          proposedMajor,
          Governance.ProtocolVersion.unsignedMinor(proposedMinor),
          currentMajor,
          Governance.ProtocolVersion.unsignedMinor(currentMinor));
    }
  }

  /**
   * {@code ConwayGovPredFailure.InvalidGuardrailsScriptHash} (GOV Sum 11) — a proposal's guardrails
   * script hash does not match the constitution's. Wire {@code [11, provided, expected]}, each a
   * {@code StrictMaybe ScriptHash} ({@code []}/{@code [hash28]}). Maps to 3163 {@code
   * {providedHash, expectedHash}} (each nullable).
   */
  record InvalidGuardrailsScriptHash(byte[] provided, byte[] expected) implements ConwayApplyTxErr {
    public InvalidGuardrailsScriptHash {
      provided = provided == null ? null : provided.clone();
      expected = expected == null ? null : expected.clone();
    }
  }

  /**
   * {@code MalformedReferenceScripts} (UTXOW Sum 17, {@code NonEmptySet ScriptHash}) — the
   * reference scripts of the transaction's outputs and collateral-return output that fail to
   * deserialize at the ledger's protocol version (NDC-2; cardano-ledger {@code a8202cd7f3} {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:249-290}; tag {@code
   * cardano-ledger-conway-1.22.1.0} {@code :253-277}; Conway {@code Sum 17} at {@code
   * Conway/Rules/Utxow.hs:255}, pin).
   */
  record MalformedReferenceScripts(List<byte[]> scriptHashes) implements ConwayApplyTxErr {
    public MalformedReferenceScripts {
      scriptHashes = copyHashes(scriptHashes);
    }
  }

  /**
   * {@code IncorrectDepositDELEG} (DELEG Sum 1, {@code Coin}) — the pre-protocol-11 form of both a
   * wrong registration deposit and a wrong deregistration refund: {@code
   * hardforkConwayDELEGIncorrectDepositsAndRefunds pv = pvMajor pv > 10} selects {@link
   * DelegDepositMismatch} (Sum 7) / {@link DelegRefundMismatch} (Sum 8) from major 11 on, and this
   * constructor below (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Deleg.hs:196-208,
   * :243-256}, {@code Conway/Era.hs:266-267}; CN80/CN81/CN86). Carries the supplied coin.
   */
  record DelegIncorrectDeposit(long deposit) implements ConwayApplyTxErr {}

  /**
   * {@code RefundIncorrectDELEG} (DELEG Sum 8, {@code Mismatch RelEQ Coin}) — a deregistration
   * whose declared refund differs from the registered deposit, from protocol major 11 on ({@code
   * Conway/Rules/Deleg.hs:243-256}; CN81/CN86). Wire {@code [8, [supplied, expected]]}.
   */
  record DelegRefundMismatch(long provided, long expected) implements ConwayApplyTxErr {}

  /**
   * {@code ConwayDRepIncorrectRefund} (GOVCERT Sum 4) — a DRep deregistration whose declared refund
   * differs from the registered deposit. A {@code Mismatch Coin} encoded {@code ToGroup} (Conway:
   * {@code [4, provided, expected]}; Dijkstra nested) ({@code Conway/Rules/GovCert.hs:135,
   * :236-242}; CN87).
   */
  record DRepIncorrectRefund(long provided, long expected) implements ConwayApplyTxErr {}

  /**
   * {@code DisallowedVotesDuringBootstrap} (GOV Sum 13, {@code NonEmpty (Voter, GovActionId)}) —
   * votes a DRep may not cast while the chain is in the bootstrap phase ({@code
   * Conway/Rules/Gov.hs:288}; CN96). Same wire shape as {@link DisallowedVoters}.
   */
  record DisallowedVotesDuringBootstrap(List<VoterVote> votes) implements ConwayApplyTxErr {
    public DisallowedVotesDuringBootstrap {
      votes = List.copyOf(votes);
    }
  }

  /**
   * {@code MalformedProposal} (GOV Sum 1) — a {@code ParameterChange} proposal whose update is not
   * well formed. Upstream carries the whole {@code GovAction}; the only action {@code
   * actionWellFormed} can refuse is the parameter change, so bean carries its three fields: the
   * previous action id (absent = null), the verbatim {@code PParamsUpdate} CBOR and the guardrails
   * script hash ({@code Conway/Rules/Gov.hs:392-398}; CN82).
   */
  record MalformedProposal(
      Optional<Transaction.Input> prevAction,
      byte[] protocolParamUpdate,
      Optional<byte[]> guardrailScriptHash)
      implements ConwayApplyTxErr {
    public MalformedProposal {
      protocolParamUpdate = protocolParamUpdate.clone();
      guardrailScriptHash = guardrailScriptHash.map(byte[]::clone);
    }
  }

  /**
   * {@code ExpirationEpochTooSmall} (GOV Sum 7, {@code NonEmptyMap (Credential ColdCommitteeRole)
   * EpochNo}) — the committee members an {@code UpdateCommittee} adds whose expiration epoch is not
   * after the current epoch. Wire {@code [7, {cred => epoch}]} ({@code Conway/Rules/Gov.hs:553-555};
   * CN83). Every offending member, in credential order.
   */
  record ExpirationEpochTooSmall(List<Member> members) implements ConwayApplyTxErr {
    public ExpirationEpochTooSmall {
      members = List.copyOf(members);
    }

    /** One offending member: its cold credential and the (too small) expiration epoch. */
    public record Member(Cred credential, long epoch) {}
  }

  /**
   * {@code UnspendableUTxONoDatumHash} (UTXOW Sum 14, {@code NonEmptySet TxIn}) — script-locked
   * spending inputs, of a PlutusV1/V2 script, whose output carries no datum hash ({@code
   * Conway/Rules/Utxow.hs:252}, Alonzo {@code Utxow.hs:310}; CN102).
   */
  record UnspendableUtxoNoDatumHash(List<Transaction.Input> inputs) implements ConwayApplyTxErr {
    public UnspendableUtxoNoDatumHash {
      inputs = List.copyOf(inputs);
    }
  }

  /**
   * Defensive deep copy of a list of hash byte arrays: a record that carries {@code byte[]} must
   * copy on the way in, so a caller mutating its own array cannot rewrite a constructed value.
   */
  private static List<byte[]> copyHashes(List<byte[]> hashes) {
    return hashes.stream().map(byte[]::clone).toList();
  }
}
