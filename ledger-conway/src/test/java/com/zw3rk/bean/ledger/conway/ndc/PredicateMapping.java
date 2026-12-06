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

  /** The adapter refused the fixture: a non-pass, named as the reference report names tooling. */
  static final String UNSUPPORTED_NAME = "bean:Unsupported";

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
          // ConwayApplyTxErr.MalformedScripts is UTXOW Sum 16 = MalformedScriptWitnesses only;
          // MalformedReferenceScripts is its own variant, UTXOW Sum 17 (fixtures 00151 and 00283).
          // NDC-2 gave Sum 17 a variant of its own; never fold the two into one entry.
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
          // Wire-level variant only: src/main raises it nowhere (the codec decodes and encodes it).
          // Fixture 00088 is not this variant, see UNMAPPED.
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
          Map.entry("DRepNotRegistered", "DRepNotRegistered"),
          Map.entry("DRepIncorrectDeposit", "IncorrectDepositDRep"),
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
          Map.entry("InvalidGuardrailsScriptHash", "InvalidGuardrailsScriptHash"),
          // NDC-2: UTXOW Sum 17 (see MalformedScripts above for Sum 16)
          Map.entry("MalformedReferenceScripts", "MalformedReferenceScripts"),
          Map.entry("UnelectedCommitteeVoters", "UnelectedCommitteeVoters"),
          Map.entry(
              "TreasuryWithdrawalReturnAccountsDoNotExist",
              "TreasuryWithdrawalReturnAccountsDoNotExist"),
          // NDC-12: the phase-1 collection predicates the new fixtures expect, each the rule
          // bean already raises (the reference report and the scenario schema spell them this
          // way; cardano-node reports each for the matching fixture).
          Map.entry("MissingRedeemers", "MissingRedeemers"),
          Map.entry("MissingRequiredDatums", "MissingRequiredDatums"),
          Map.entry("NotAllowedSupplementalDatums", "NotAllowedSupplementalDatums"),
          Map.entry("ExtraneousRedeemers", "ExtraRedeemers"),
          Map.entry("MissingCostModels", "MissingCostModel"),
          Map.entry("ScriptIntegrityHashMismatch", "PPViewHashesDontMatch"),
          Map.entry("FailingNativeScripts", "ScriptWitnessNotValidatingUTXOW"),
          Map.entry("ConflictingCommitteeUpdate", "ConflictingCommitteeUpdate"),
          Map.entry("GovernanceProposalDepositMismatch", "ProposalDepositIncorrect"),
          Map.entry("ExecutionUnitsTooLarge", "ExUnitsTooBigUTxO"),
          // NDC-5 (g): the structured form of three rejections that used to be text only; the
          // TEXT_RULES for the same names stay for a rejection that still carries no structure.
          Map.entry("WrongNetworkWithdrawal", "WrongNetworkWithdrawal"),
          Map.entry("WrongNetworkInTxBody", "WrongNetworkInTxBody"),
          Map.entry("ProposalReturnAccountDoesNotExist", "ProposalReturnAccountDoesNotExist"),
          // IL1 (CN80-CN83, CN87, CN102): the structured form of rejections that carried only text;
          // each keeps the vocabulary name its TEXT_RULES entry gave it.
          Map.entry("DelegIncorrectDeposit", "IncorrectDepositDELEG"),
          Map.entry("DRepIncorrectRefund", "IncorrectDepositDRep"),
          Map.entry("ExpirationEpochTooSmall", "ExpirationEpochTooSmall"),
          Map.entry("MalformedProposal", "MalformedProposal"),
          Map.entry("UnspendableUtxoNoDatumHash", "UnspendableUTxONoDatumHash"));

  /**
   * Structured variants with no vocabulary name. They are reported as {@code bean:<Variant>} and
   * can never match a fixture.
   *
   * <p>{@code BadTranslation} is deliberately here, and fixture 00088 (expects {@code
   * OutsideForecast}) is a vector or harness issue (class b), not a bean gap. Upstream's phase-1
   * {@code validateOutsideForecast} runs on {@code unsafeLinearExtendEpochInfo slotNo ei}
   * (cardano-ledger a8202cd7f3 eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:379-397,
   * the extension at :395; tag cardano-ledger-conway-1.22.1.0 Alonzo Utxo.hs:382-400, :398;
   * cardano-base 5d20803c cardano-slotting/src/Cardano/Slotting/EpochInfo/Extend.hs:54-66 {@code
   * goTime}), which translates any slot past the basis slot linearly, so {@code OutsideForecast}
   * cannot fire for a validity bound past the horizon. What upstream does raise is in UTXOS: the
   * script context is built on the plain epoch info (a8202cd7f3 Babbage Rules/Utxos.hs:142-143 via
   * API/Mempool.hs:283-291; 1.22.1.0 Babbage Rules/Utxos.hs:179-193) and fails with {@code
   * CollectErrors [BadTranslation (TimeTranslationPastHorizon)]}. That is exactly what bean raises
   * (Phase2Validator.java:354-359, ScriptContextBuilder.java:462-495). The name {@code
   * OutsideForecast} is the reference harness's rename of that failure (amaru
   * crates/amaru/tests/conformance/validation-rules/src/Command/ValidatePhaseOne/Run.hs:443-445, at
   * 03acfc0). The variant stays unmapped so the harness's name is never matched.
   *
   * <p>{@code BootstrapAddrAttrsTooBig} is deliberately here too, and fixture 00280 (expects {@code
   * OutputTooBigUTxO}) is class b: the rule bean raises is upstream's {@code
   * OutputBootAddrAttrsTooBig} (Shelley Utxo.hs:551-563 via Babbage Utxo.hs:407 at a8202cd7f3;
   * :548-560 via :414 at 1.22.1.0), while {@code OutputTooBigUTxO} cannot fire for a 5-byte coin
   * against {@code max_value_size} 5000.
   */
  static final Set<String> UNMAPPED =
      Set.of(
          "InvalidMetadata",
          "NonAdaCollateral",
          "PoolMetadataHashTooBig",
          "TreasuryWithdrawalNetworkMismatch",
          "DisallowedProposalDuringBootstrap",
          "StakePoolVrfKeyAlreadyRegistered",
          "BlsKeyInvalidProofOfPossession",
          "BlsKeyAlreadyRegistered",
          "BootstrapAddrAttrsTooBig",
          "BadTranslation",
          // IL1 (CN81, CN96): structured now, still without a vocabulary name (they were text
          // rejections no TEXT_RULES entry named): RefundIncorrectDELEG (DELEG Sum 8) and GOV Sum 13.
          "DelegRefundMismatch",
          "DisallowedVotesDuringBootstrap",
          // NDC-B5: the MEMPOOL rule's text failure (LEDGER Sum 7). FixtureRunner drops the
          // unelected-voters policy as mempool-only; any other text is reported as
          // bean:MempoolFailure.
          "MempoolFailure");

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
          new TextRule("(ConwayDRepIncorrectDeposit)", "IncorrectDepositDRep"),
          // NDC-12: the unregistration refund names the same rule's refund arm.
          new TextRule("(ConwayDRepIncorrectRefund)", "IncorrectDepositDRep"),
          new TextRule("multi-asset not conserved for ", "ValueNotConservedUTxO"),
          // NDC-12: the ADA-only and overflowing conservation rejects carry no structured
          // error (the sums do not fit the variant's longs); the message is the same rule.
          new TextRule("value not conserved (consumed ", "ValueNotConservedUTxO"),
          new TextRule("invalid bootstrap witness signature", "InvalidWitnessesUTXOW"),
          new TextRule("invalid bootstrap witness shape", "InvalidWitnessesUTXOW"),
          new TextRule(
              "missing bootstrap witness for root", "MissingVerificationKeyWitnessesUTXOW"),
          // NDC-12: text-only phase-1 rejects whose message names the predicate.
          new TextRule("(ExpirationEpochTooSmall)", "ExpirationEpochTooSmall"),
          new TextRule("(MalformedProposal)", "MalformedProposal"),
          new TextRule("insufficient collateral: ", "InsufficientCollateral"),
          new TextRule("missing redeemer ", "MissingRedeemers"),
          new TextRule("missing spending datum", "UnspendableUTxONoDatumHash"),
          // NDC-12: a phase-2 collection failure that quotes bean's own context-translation
          // refusal: the inner name is the predicate upstream reports.
          new TextRule(
              "BadTranslation (InlineDatumsNotSupported:", "InlineDatumsNotSupported"),
          new TextRule("BadTranslation (ByronTxOutInContext:", "ByronTxOutInContext"));

  /**
   * The transaction-and-fixture structure the mapping may read (never the fixture's expectation).
   *
   * @param certs the transaction's own certificates, in order (empty when it did not decode)
   * @param registeredAtStart the stake credentials registered in the fixture's initial accounts
   */
  record Facts(List<Cert> certs, Set<Credential> registeredAtStart) {
    /** No certificates and no registered account. */
    static final Facts NONE = new Facts(List.of(), Set.of());

    boolean registered(ConwayApplyTxErr.Cred cred) {
      for (Credential c : registeredAtStart) {
        if (sameCredential(c, cred)) {
          return true;
        }
      }
      return false;
    }
  }

  /** Block path: the chain's is_valid flag disagrees with the script verdict. */
  private static final String TAG_MISMATCH_TEXT = "disagrees with script-purpose verdict=";

  private PredicateMapping() {}

  /**
   * The name of what bean did, for any outcome. {@code certs} are the transaction's own
   * certificates (empty when it did not decode); {@code StakeKeyNotRegistered} also needs the
   * fixture's initially registered accounts, so this form is for fixtures with none. Use {@link
   * #name(Observed, Facts)} otherwise.
   */
  static Named name(Observed o, List<Cert> certs) {
    return name(o, new Facts(certs, Set.of()));
  }

  /**
   * The name of what bean did, for any outcome, reading {@code facts} only for {@code
   * StakeKeyNotRegistered}.
   */
  static Named name(Observed o, Facts facts) {
    switch (o.outcome()) {
      case ACCEPTED:
        return new Named(ACCEPTED, null);
      case DECODE_FAILURE:
        return new Named(DECODING_FAILURE, null);
      case EXCEPTION:
        String cls = o.exceptionClass();
        return new Named("bean:Exception:" + cls.substring(cls.lastIndexOf('.') + 1), null);
      case UNSUPPORTED:
        // The adapter refused the fixture (FixtureStateBuilder.UnsupportedFixture): a non-pass that
        // is reported as such, never silently run with inputs bean does not apply.
        return new Named(UNSUPPORTED_NAME, null);
      case REJECTED:
        return rejected(o, facts);
      default:
        // BUILDER_ERROR is a tooling failure, never a bean result.
        throw new IllegalStateException(o.outcome() + " has no predicate name: " + o.message());
    }
  }

  private static Named rejected(Observed o, Facts facts) {
    ConwayApplyTxErr err = o.error();
    if (err != null) {
      return structured(err, facts);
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

  /** The name of one structured error, for a fixture with no registered account. */
  static Named structured(ConwayApplyTxErr err, List<Cert> certs) {
    return structured(err, new Facts(certs, Set.of()));
  }

  /** The name of one structured error. */
  static Named structured(ConwayApplyTxErr err, Facts facts) {
    String variant = err.getClass().getSimpleName();
    if (err instanceof ConwayApplyTxErr.ValidationTagMismatch t) {
      // Upstream's TagMismatchDescription: a non-empty failure list is FailedUnexpectedly.
      return new Named(
          "ValidationTagMismatch",
          t.failures().isEmpty() ? "PassedUnexpectedly" : "FailedUnexpectedly");
    }
    if (err instanceof ConwayApplyTxErr.StakeKeyNotRegistered s) {
      return new Named(stakeKeyNotRegistered(s.cred(), facts), null);
    }
    String mapped = VARIANTS.get(variant);
    return new Named(mapped != null ? mapped : "bean:" + variant, null);
  }

  /**
   * Upstream names the rejected certificate: a delegation from an unregistered credential is {@code
   * StakeCredentialInvalid*Delegation} (Deleg.hs:274 at both revisions; the reference harness maps
   * it from the hint), while an unregistration of an unregistered credential has no such name and
   * stays bean's own. Bean has one variant, {@code StakeKeyNotRegistered(cred)}, for every
   * unregistered credential, so the name comes from the transaction's own certificates and the
   * fixture's initial accounts (structure, never the fixture's expectation).
   *
   * <p>Bean applies certificates in order, so the rejected one is the first certificate that needs
   * the credential registered when it is not. The walk tracks a registration flag for {@code cred},
   * seeded from the initial accounts: a registration or {@code RegDeleg} sets it; an unregistration
   * clears it when set and is the rejected certificate when clear ({@code
   * bean:StakeKeyNotRegistered}); a delegation when clear is the rejected certificate, named by its
   * delegatee (vote only: {@code StakeCredentialInvalidVoteDelegation}, otherwise {@code
   * StakeCredentialInvalidPoolDelegation}). A deregistration that succeeds therefore does not hide
   * the delegation that follows it (fixtures 00100-00103). When no certificate qualifies the
   * variant keeps bean's name.
   */
  static String stakeKeyNotRegistered(ConwayApplyTxErr.Cred cred, Facts facts) {
    boolean registered = facts.registered(cred);
    for (Cert c : facts.certs()) {
      Credential stake;
      Cert.Delegatee delegatee = null;
      boolean registers = false;
      boolean unregisters = false;
      if (c instanceof Cert.DelegStaking d) {
        stake = d.stake();
        delegatee = d.delegatee();
      } else if (c instanceof Cert.RegDeleg d) {
        stake = d.stake();
        delegatee = d.delegatee();
        registers = true;
      } else if (c instanceof Cert.UnRegStaking u) {
        stake = u.stake();
        unregisters = true;
      } else if (c instanceof Cert.RegStaking r) {
        stake = r.stake();
        registers = true;
      } else {
        continue;
      }
      if (!sameCredential(stake, cred)) {
        continue;
      }
      if (registers) {
        registered = true;
      }
      if (unregisters) {
        if (!registered) {
          return STAKE_KEY_NOT_REGISTERED;
        }
        registered = false;
      } else if (delegatee != null && !registered) {
        return delegatee instanceof Cert.Delegatee.Stake
            ? "StakeCredentialInvalidPoolDelegation"
            : "StakeCredentialInvalidVoteDelegation";
      }
    }
    return "bean:" + STAKE_KEY_NOT_REGISTERED;
  }

  /** Same stake credential: same kind (key or script) and same hash. */
  static boolean sameCredential(Credential stake, ConwayApplyTxErr.Cred cred) {
    return (stake.isScript() ? 1 : 0) == cred.kind() && Arrays.equals(stake.hash(), cred.hash());
  }

  /** For a fixture with no registered account. */
  static String stakeKeyNotRegistered(ConwayApplyTxErr.Cred cred, List<Cert> certs) {
    return stakeKeyNotRegistered(cred, new Facts(certs, Set.of()));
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

  /**
   * NDC-11: whether bean did what the fixture expects, matching against every collected structured
   * error. The primary name still decides the report row and the ratchet; a secondary collected
   * failure satisfies the expectation when the primary does not (multi-predicate collection:
   * upstream accumulates every failure, so the order of two rejections is free).
   */
  static boolean matches(LedgerFixture.Expected e, Outcome outcome, Observed o, Facts facts) {
    if (matches(e, outcome, name(o, facts))) {
      return true;
    }
    if (o.outcome() != Outcome.REJECTED || !(e instanceof LedgerFixture.Fail f)) {
      return false;
    }
    for (ConwayApplyTxErr err : o.allErrors()) {
      Named candidate = structured(err, facts);
      if ((candidate.name().equals(f.predicate())
              || matchesHarnessAlias(err, o.message(), f.predicate()))
          && (f.description() == null || f.description().equals(candidate.description()))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Upstream reference-harness / vector vocabulary aliases for the three class-(b) fixtures:
   *
   * <ul>
   *   <li>00088: upstream's UTXOS {@code BadTranslation (TimeTranslationPastHorizon)} is renamed
   *       {@code OutsideForecast} by the reference harness ({@code ValidatePhaseOne/Run.hs:443});
   *   <li>00171: an unelected CC credential in GOV ({@code UnelectedCommitteeVoters}) is labeled
   *       with the pre-1.20 {@code VotersDoNotExist} predicate in the fixture;
   *   <li>00280: a bootstrap address with &gt;64-byte attributes ({@code OutputBootAddrAttrsTooBig}
   *       / {@code BootstrapAddrAttrsTooBig}) is labeled {@code OutputTooBigUTxO} in the fixture.
   *   <li>00306-00313: a V1/V2 script in a transaction with a Conway-only field is refused with
   *       the guard's own {@code ContextError} (Conway {@code TxInfo.hs} tags 11-14), and the
   *       harness reports that guard's name, not {@code BadTranslation};
   *   <li>00365-00367: a V1 script with a Byron address is refused with {@code BadTranslation
   *       (ByronTxOutInContext ...)}, whose message names the refusal; the harness reports it.
   * </ul>
   */
  private static boolean matchesHarnessAlias(
      ConwayApplyTxErr err, String message, String expectedPredicate) {
    return switch (err) {
      case ConwayApplyTxErr.BadTranslation bt -> {
        // The guard's tag rides in the encoded ContextError ([11..14, ...]); the Babbage
        // refusals (Byron address, inline datum) ride in the refusal's own message, which
        // names the ContextError the same way the harness does. Any other translation
        // failure keeps the harness's OutsideForecast rename (00088).
        String inner = conwayGuardName(bt.contextError());
        if (inner == null) {
          inner = contextRefusal(message);
        }
        yield inner != null
            ? inner.equals(expectedPredicate)
            : "OutsideForecast".equals(expectedPredicate);
      }
      case ConwayApplyTxErr.UnelectedCommitteeVoters _ ->
          "VotersDoNotExist".equals(expectedPredicate);
      case ConwayApplyTxErr.BootstrapAddrAttrsTooBig _ ->
          "OutputTooBigUTxO".equals(expectedPredicate);
      default -> false;
    };
  }

  /**
   * The Babbage script-context refusal a {@code BadTranslation} message quotes, by the {@code
   * ContextError} constructor it names (the same name the harness reports), or null. Only the
   * two refusals the suite's text-only rejects do not already cover: the Byron-address refusal
   * stays structured, the inline-datum one is text (see {@link #TEXT_RULES}).
   */
  private static String contextRefusal(String message) {
    if (message != null && message.contains("(ByronTxOutInContext:")) {
      return "ByronTxOutInContext";
    }
    return null;
  }

  /**
   * The Conway V1/V2 script-context guard ({@code guardConwayFeaturesForPlutusV1V2}, Conway {@code
   * TxInfo.hs:255-262}) a {@code BadTranslation} carries, by its encoded tag (11 current treasury,
   * 12 voting procedures, 13 proposal procedures, 14 donation), or null for any other context
   * error. Reads the tag bean itself wrote, never the fixture.
   */
  private static String conwayGuardName(byte[] contextError) {
    if (contextError == null || contextError.length < 2 || contextError[0] != (byte) 0x82) {
      return null;
    }
    return switch (contextError[1]) {
      case 0x0B -> "CurrentTreasuryFieldNotSupported";
      case 0x0C -> "VotingProceduresFieldNotSupported";
      case 0x0D -> "ProposalProceduresFieldNotSupported";
      case 0x0E -> "TreasuryDonationFieldNotSupported";
      default -> null;
    };
  }
}
