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
package com.zw3rk.bean.ledger.conway.ndc;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Observed;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Outcome;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Names what bean did in the vocabulary of the fixtures' {@code expected.predicate} (the Haskell
 * constructor names amaru's fixture format uses, e.g. {@code BadInputsUTxO}). The name is the first
 * failure bean raised: structured error first, then message text, and when neither names a
 * predicate, {@code bean:<Variant>} or {@code bean:text}. A {@code bean:*} name is never a pass.
 *
 * <p>The mapping is a lookup of what bean ALREADY says. It never reads the fixture's expectation,
 * and it adds no rule: where bean raises a different predicate than upstream (wrong order, a merged
 * variant, a text-only reject), the difference stays visible as a mismatch.
 */
final class PredicateMapping {

  /** What bean did, named. {@code description} is set only for {@code ValidationTagMismatch}. */
  record Named(String name, String description) {
    /** The ratchet and details form: {@code name} or {@code name/description}. */
    String full() {
      return description == null ? name : name + "/" + description;
    }
  }

  /** Bean accepted the transaction. */
  static final String ACCEPTED = "Accepted";

  /** The envelope did not decode (the reference report uses this exact string). */
  static final String DECODING_FAILURE = "DecodingFailure";

  /** The simple name of the variant that is mapped from the transaction's own certificates. */
  static final String STAKE_KEY_NOT_REGISTERED = "StakeKeyNotRegistered";

  /** Structured variant (simple class name) to vocabulary name. */
  static final Map<String, String> VARIANTS =
      Map.ofEntries(
          Map.entry("BadInputsUtxo", "BadInputsUTxO"),
          Map.entry("FeeTooSmall", "FeeTooSmallUTxO"),
          Map.entry("InputSetEmpty", "InputSetEmptyUTxO"),
          Map.entry("MaxTxSize", "MaxTxSizeUTxO"),
          Map.entry("MissingScripts", "MissingScriptWitnessesUTXOW"),
          Map.entry("ExtraneousScripts", "ExtraneousScriptWitnessesUTXOW"),
          // Bean has one variant for upstream's MalformedScriptWitnesses and
          // MalformedReferenceScripts; the vocabulary name is the witness one.
          Map.entry("MalformedScripts", "MalformedScriptWitnesses"),
          Map.entry("MissingMetadataHash", "MissingTxBodyMetadataHash"),
          Map.entry("MissingMetadata", "MissingTxMetadata"),
          Map.entry("MissingSignatories", "MissingVerificationKeyWitnessesUTXOW"),
          Map.entry("NoCollateralInputs", "NoCollateralInputs"),
          Map.entry("InvalidWitnesses", "InvalidWitnessesUTXOW"),
          Map.entry("OutsideValidityInterval", "OutsideValidityIntervalUTxO"),
          Map.entry("ConflictingMetadataHash", "ConflictingMetadataHash"),
          Map.entry("InsufficientCollateral", "InsufficientCollateral"),
          Map.entry("IncorrectTotalCollateral", "IncorrectTotalCollateralField"),
          Map.entry("OutsideForecast", "OutsideForecast"),
          Map.entry("ValueNotConserved", "ValueNotConservedUTxO"),
          Map.entry("WithdrawalsMissingAccounts", "WithdrawalsNotInRewardsCERTS"),
          Map.entry("IncompleteWithdrawals", "WithdrawalsNotInRewardsCERTS"),
          Map.entry("ExceededBalancesInWithdrawals", "WithdrawalsNotInRewardsCERTS"),
          Map.entry("WrongNetwork", "WrongNetworkInTxOutput"),
          Map.entry("OutputTooBig", "OutputTooBigUTxO"),
          Map.entry("BabbageOutputTooSmall", "BabbageOutputTooSmallUTxO"),
          Map.entry("BabbageNonDisjointRefInputs", "BabbageNonDisjointRefInputs"),
          Map.entry("WithdrawalsNotDelegatedToDRep", "ConwayWdrlNotDelegatedToDRep"),
          Map.entry("DRepAlreadyRegistered", "DRepAlreadyRegistered"),
          Map.entry("UnknownCommitteeMember", "CommitteeIsUnknown"),
          Map.entry("CommitteeHasPreviouslyResigned", "CommitteeHasPreviouslyResigned"),
          Map.entry("GovActionsDoNotExist", "GovActionsDoNotExist"),
          Map.entry("VotersDoNotExist", "VotersDoNotExist"),
          Map.entry("DisallowedVoters", "DisallowedVoters"),
          Map.entry("VotingOnExpiredActions", "VotingOnExpiredGovAction"),
          Map.entry("RefScriptsSizeTooBig", "ConwayTxRefScriptsSizeTooBig"),
          Map.entry("StakeKeyAlreadyRegistered", "StakeKeyRegistered"),
          Map.entry("StakeKeyNonZeroBalance", "StakeKeyHasNonZeroAccountBalance"),
          Map.entry("DelegateeStakePoolNotRegistered", "DelegateeStakePoolNotRegistered"),
          Map.entry("DelegDepositMismatch", "IncorrectDepositDELEG"),
          Map.entry("PoolNotRegistered", "StakePoolNotRegisteredOnKeyPOOL"),
          Map.entry("StakePoolCostTooLow", "StakePoolCostTooLowPOOL"),
          Map.entry("StakePoolRetirementWrongEpoch", "StakePoolRetirementWrongEpochPOOL"),
          Map.entry("DelegateeDRepNotRegistered", "DelegateeDRepNotRegistered"),
          Map.entry("WrongNetworkPool", "WrongNetworkPOOL"),
          Map.entry("ProposalNetworkMismatch", "ProposalProcedureNetworkIdMismatch"),
          Map.entry("ZeroTreasuryWithdrawals", "TreasuryWithdrawalsAllZeros"),
          Map.entry("TreasuryValueMismatch", "ConwayTreasuryValueMismatch"),
          Map.entry("TooManyCollateralInputs", "TooManyCollateralInputs"),
          Map.entry("ScriptsNotPaidUtxo", "ScriptsNotPaidUTxO"),
          Map.entry("ValidationTagMismatch", "ValidationTagMismatch"),
          Map.entry("InvalidPrevGovActionId", "InvalidPrevGovActionId"),
          Map.entry("ProposalCantFollow", "ProposalCantFollow"),
          Map.entry("InvalidGuardrailsScriptHash", "InvalidGuardrailsScriptHash"));

  /**
   * Structured variants with no vocabulary name. They are reported as {@code bean:<Variant>} and
   * can never match a fixture. {@code BadTranslation} is deliberately here: upstream has a phase-1
   * UTXO rule, {@code validateOutsideForecast} (cardano-ledger a8202cd7f3
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:379-397, run from
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:380 before the UTXOS sub-rule), that
   * raises {@code OutsideForecast} when a transaction with redeemers has a validity upper bound
   * past the forecast horizon. Bean lacks that rule and only hits the horizon inside phase 2 as
   * {@code BadTranslation (TimeTranslationPastHorizon)} (fixture 00088, an NDC-5 gap). Renaming
   * bean's phase-2 error to the phase-1 predicate would hide the missing rule, so it stays
   * unmapped.
   */
  static final Set<String> UNMAPPED =
      Set.of(
          "InvalidMetadata",
          "FailingNativeScripts",
          "NonAdaCollateral",
          "ExecutionUnitsTooLarge",
          "GovernanceProposalDepositMismatch",
          "DRepNotRegistered",
          "DRepIncorrectDeposit",
          "PoolMetadataHashTooBig",
          "TreasuryWithdrawalNetworkMismatch",
          "DisallowedProposalDuringBootstrap",
          "MissingRequiredDatums",
          "NotAllowedSupplementalDatums",
          "StakePoolVrfKeyAlreadyRegistered",
          "BlsKeyInvalidProofOfPossession",
          "BootstrapAddrAttrsTooBig",
          "ExtraneousRedeemers",
          "ScriptIntegrityHashMismatch",
          "MissingRedeemers",
          "MissingCostModels",
          "BadTranslation",
          "ConflictingCommitteeUpdate");

  /** A message fragment that names a predicate and the predicate it names. */
  private record TextRule(String fragment, String name) {}

  /**
   * Text-only rejections whose message names the predicate. First match wins. Only messages bean
   * itself writes to say exactly this; a message that merely mentions a related word is not here.
   * Admission's decode verdict ({@code "malformed transaction: "}) is not a text rule: {@link
   * FixtureRunner} turns it into {@link Outcome#DECODE_FAILURE}, which {@link #name} names itself.
   */
  private static final List<TextRule> TEXT_RULES =
      List.of(
          new TextRule("tx body on wrong network (", "WrongNetworkInTxBody"),
          new TextRule("withdrawal reward account on wrong network (", "WrongNetworkWithdrawal"),
          new TextRule("(ProposalReturnAccountDoesNotExist)", "ProposalReturnAccountDoesNotExist"),
          new TextRule("multi-asset not conserved for ", "ValueNotConservedUTxO"),
          new TextRule("invalid bootstrap witness signature", "InvalidWitnessesUTXOW"),
          new TextRule("invalid bootstrap witness shape", "InvalidWitnessesUTXOW"),
          new TextRule(
              "missing bootstrap witness for root", "MissingVerificationKeyWitnessesUTXOW"));

  /** Block path: the chain's is_valid flag disagrees with the script verdict. */
  private static final String TAG_MISMATCH_TEXT = "disagrees with script-purpose verdict=";

  private PredicateMapping() {}

  /**
   * The name of what bean did, for any outcome. {@code certs} are the transaction's own
   * certificates (empty when it did not decode); only {@code StakeKeyNotRegistered} reads them.
   */
  static Named name(Observed o, List<Cert> certs) {
    switch (o.outcome()) {
      case ACCEPTED:
        return new Named(ACCEPTED, null);
      case DECODE_FAILURE:
        return new Named(DECODING_FAILURE, null);
      case EXCEPTION:
        String cls = o.exceptionClass();
        return new Named("bean:Exception:" + cls.substring(cls.lastIndexOf('.') + 1), null);
      case REJECTED:
        return rejected(o, certs);
      default:
        // UNSUPPORTED and BUILDER_ERROR are tooling failures, never a bean result.
        throw new IllegalStateException(o.outcome() + " has no predicate name: " + o.message());
    }
  }

  private static Named rejected(Observed o, List<Cert> certs) {
    ConwayApplyTxErr err = o.error();
    if (err != null) {
      return structured(err, certs);
    }
    String msg = o.message() == null ? "" : o.message();
    int tag = msg.indexOf(TAG_MISMATCH_TEXT);
    if (tag >= 0) {
      // "...verdict=true": the scripts passed although the transaction declared invalid.
      boolean scriptsPassed = msg.startsWith("true", tag + TAG_MISMATCH_TEXT.length());
      return new Named(
          "ValidationTagMismatch", scriptsPassed ? "PassedUnexpectedly" : "FailedUnexpectedly");
    }
    for (TextRule r : TEXT_RULES) {
      if (msg.contains(r.fragment())) {
        return new Named(r.name(), null);
      }
    }
    return new Named("bean:text", null);
  }

  /** The name of one structured error. */
  static Named structured(ConwayApplyTxErr err, List<Cert> certs) {
    String variant = err.getClass().getSimpleName();
    if (err instanceof ConwayApplyTxErr.ValidationTagMismatch t) {
      // Upstream's TagMismatchDescription: a non-empty failure list is FailedUnexpectedly.
      return new Named(
          "ValidationTagMismatch",
          t.failures().isEmpty() ? "PassedUnexpectedly" : "FailedUnexpectedly");
    }
    if (err instanceof ConwayApplyTxErr.StakeKeyNotRegistered s) {
      return new Named(stakeKeyNotRegistered(s.cred(), certs), null);
    }
    String mapped = VARIANTS.get(variant);
    return new Named(mapped != null ? mapped : "bean:" + variant, null);
  }

  /**
   * Upstream reports a delegation from an unregistered credential as {@code
   * StakeCredentialInvalid*Delegation}. Bean has one variant for every unregistered credential, so
   * the name comes from the transaction's own certificates for that credential (structural, never
   * from the fixture's expectation). Certificates apply in order, so only the FIRST certificate
   * that touches the credential can be the one bean rejected: a pool or pool-and-vote delegation is
   * a pool delegation, a vote-only delegation a vote delegation, and any other first touch (a
   * deregistration, a registration) keeps bean's own name even if a delegation follows it.
   */
  static String stakeKeyNotRegistered(ConwayApplyTxErr.Cred cred, List<Cert> certs) {
    for (Cert c : certs) {
      Credential stake;
      Cert.Delegatee delegatee;
      if (c instanceof Cert.DelegStaking d) {
        stake = d.stake();
        delegatee = d.delegatee();
      } else if (c instanceof Cert.RegDeleg d) {
        stake = d.stake();
        delegatee = d.delegatee();
      } else if (c instanceof Cert.UnRegStaking u) {
        stake = u.stake();
        delegatee = null;
      } else if (c instanceof Cert.RegStaking r) {
        stake = r.stake();
        delegatee = null;
      } else {
        continue;
      }
      if ((stake.isScript() ? 1 : 0) != cred.kind() || !Arrays.equals(stake.hash(), cred.hash())) {
        continue;
      }
      if (delegatee == null) {
        break;
      }
      return delegatee instanceof Cert.Delegatee.Vote
          ? "StakeCredentialInvalidVoteDelegation"
          : "StakeCredentialInvalidPoolDelegation";
    }
    return "bean:" + STAKE_KEY_NOT_REGISTERED;
  }

  /** The simple names of every permitted {@link ConwayApplyTxErr} variant, sorted. */
  static Set<String> permittedVariants() {
    Set<String> out = new TreeSet<>();
    for (Class<?> c : ConwayApplyTxErr.class.getPermittedSubclasses()) {
      out.add(c.getSimpleName());
    }
    return out;
  }

  // ---- matching -------------------------------------------------------------------------------

  /**
   * Whether bean did what the fixture expects. A pass fixture needs acceptance; a decoding-failure
   * fixture needs bean's decode verdict; a fail fixture needs a rejection whose predicate is the
   * expected one (and, for a tag mismatch, the expected description). Nothing else counts, and the
   * ratchet's own comparison never reads the expectation.
   */
  static boolean matches(LedgerFixture.Expected e, Outcome outcome, Named named) {
    if (e instanceof LedgerFixture.Pass) {
      return outcome == Outcome.ACCEPTED;
    }
    if (e instanceof LedgerFixture.DecodingFailure) {
      return outcome == Outcome.DECODE_FAILURE;
    }
    LedgerFixture.Fail f = (LedgerFixture.Fail) e;
    return outcome == Outcome.REJECTED
        && named.name().equals(f.predicate())
        && (f.description() == null || f.description().equals(named.description()));
  }
}
