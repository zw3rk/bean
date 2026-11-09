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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Observed;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Outcome;
import com.zw3rk.bean.ledger.conway.ndc.PredicateMapping.Named;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The error to vocabulary mapping. Inputs are hand-built; no fixture byte is used. The partition
 * test is the guard that a new {@link ConwayApplyTxErr} variant cannot reach a report unnamed.
 */
final class PredicateMappingTest {

  private static final byte[] H28 = new byte[28];
  private static final byte[] H28B = new byte[28];

  static {
    java.util.Arrays.fill(H28B, (byte) 7);
  }

  private static Observed rejected(String message, ConwayApplyTxErr err) {
    return new Observed(
        FixtureRunner.Path.ADMISSION,
        true,
        Outcome.REJECTED,
        message,
        err == null ? null : err.getClass().getSimpleName(),
        null,
        null,
        Map.of(),
        null,
        List.of(),
        0,
        err,
        err == null ? List.of() : List.of(err));
  }

  private static Observed of(Outcome outcome, String message, String exceptionClass) {
    return new Observed(
        FixtureRunner.Path.ADMISSION,
        true,
        outcome,
        message,
        null,
        null,
        exceptionClass,
        Map.of(),
        null,
        List.of(),
        0,
        null,
        List.of());
  }

  private static String text(String message) {
    return PredicateMapping.name(rejected(message, null), List.of()).full();
  }

  @Test
  void everyPermittedVariantIsMappedOrDeclaredUnmappedExactlyOnce() {
    Set<String> mapped = new TreeSet<>(PredicateMapping.VARIANTS.keySet());
    Set<String> unmapped = new TreeSet<>(PredicateMapping.UNMAPPED);
    Set<String> special = Set.of(PredicateMapping.STAKE_KEY_NOT_REGISTERED);
    Set<String> permitted = PredicateMapping.permittedVariants();

    Set<String> overlap = new TreeSet<>(mapped);
    overlap.retainAll(unmapped);
    assertTrue(overlap.isEmpty(), "both mapped and unmapped: " + overlap);
    assertTrue(
        !mapped.contains("StakeKeyNotRegistered") && !unmapped.contains("StakeKeyNotRegistered"));

    Set<String> covered = new TreeSet<>(mapped);
    covered.addAll(unmapped);
    covered.addAll(special);
    Set<String> missing = new TreeSet<>(permitted);
    missing.removeAll(covered);
    Set<String> stale = new TreeSet<>(covered);
    stale.removeAll(permitted);
    assertTrue(missing.isEmpty(), "variants with no mapping decision: " + missing);
    assertTrue(stale.isEmpty(), "mapping names no such variant: " + stale);
  }

  @Test
  void structuredErrorsMapToTheirVocabularyName() {
    Transaction.Input in = new Transaction.Input(new byte[32], 0);
    assertEquals(
        "BadInputsUTxO",
        PredicateMapping.structured(new ConwayApplyTxErr.BadInputsUtxo(List.of(in)), List.of())
            .full());
    assertEquals(
        "FeeTooSmallUTxO",
        PredicateMapping.structured(new ConwayApplyTxErr.FeeTooSmall(2, 1), List.of()).full());
    assertEquals(
        "MaxTxSizeUTxO",
        PredicateMapping.structured(new ConwayApplyTxErr.MaxTxSize(2, 1), List.of()).full());
    assertEquals(
        "InputSetEmptyUTxO",
        PredicateMapping.structured(new ConwayApplyTxErr.InputSetEmpty(), List.of()).full());
    assertEquals(
        "DRepNotRegistered",
        PredicateMapping.structured(
                new ConwayApplyTxErr.DRepNotRegistered(new ConwayApplyTxErr.Cred(0, H28)),
                List.of())
            .full());
    assertEquals(
        "IncorrectDepositDRep",
        PredicateMapping.structured(new ConwayApplyTxErr.DRepIncorrectDeposit(2, 1), List.of())
            .full());
  }

  @Test
  void validationTagMismatchCarriesUpstreamsDescription() {
    ConwayApplyTxErr passed = new ConwayApplyTxErr.ValidationTagMismatch(false, List.of());
    ConwayApplyTxErr failed =
        new ConwayApplyTxErr.ValidationTagMismatch(
            true, List.of(new ConwayApplyTxErr.PlutusFailure("x", new byte[0])));
    assertEquals(
        new Named("ValidationTagMismatch", "PassedUnexpectedly"),
        PredicateMapping.structured(passed, List.of()));
    assertEquals(
        new Named("ValidationTagMismatch", "FailedUnexpectedly"),
        PredicateMapping.structured(failed, List.of()));
    assertEquals(
        "ValidationTagMismatch/FailedUnexpectedly",
        PredicateMapping.structured(failed, List.of()).full());
  }

  @Test
  void variantsWithoutAVocabularyNameStayBeanNamed() {
    // BadTranslation is NOT renamed OutsideForecast: that name is the reference harness's rename of
    // upstream's own UTXOS CollectErrors [BadTranslation (TimeTranslationPastHorizon)] (amaru
    // Run.hs:443-445). Upstream's phase-1 validateOutsideForecast cannot fire (it runs on
    // unsafeLinearExtendEpochInfo, a8202cd7f3 Alonzo Utxo.hs:395), so bean's error equals
    // upstream's and 00088 stays a class-(b) vector issue.
    assertEquals(
        "bean:BadTranslation",
        PredicateMapping.structured(new ConwayApplyTxErr.BadTranslation(new byte[] {1}), List.of())
            .full());
    assertEquals(
        "bean:BootstrapAddrAttrsTooBig",
        PredicateMapping.structured(
                new ConwayApplyTxErr.BootstrapAddrAttrsTooBig(List.of()), List.of())
            .full());
  }

  private static final Credential KEY = Credential.keyHash(H28);
  private static final Credential OTHER = Credential.keyHash(H28B);
  private static final ConwayApplyTxErr.Cred CRED = new ConwayApplyTxErr.Cred(0, H28);
  private static final Cert.Delegatee POOL = new Cert.Delegatee.Stake(H28B);
  private static final Cert.Delegatee VOTE = new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain());
  private static final Cert.Delegatee BOTH =
      new Cert.Delegatee.StakeVote(H28B, new Cert.DRep.AlwaysAbstain());

  private static PredicateMapping.Facts facts(Set<Credential> registered, Cert... certs) {
    return new PredicateMapping.Facts(List.of(certs), registered);
  }

  private static String stakeKey(Set<Credential> registered, Cert... certs) {
    return PredicateMapping.stakeKeyNotRegistered(CRED, facts(registered, certs));
  }

  @Test
  void aDelegationFromAnUnregisteredCredentialIsNamedByItsDelegatee() {
    Set<Credential> none = Set.of();
    assertEquals(
        "StakeCredentialInvalidPoolDelegation", stakeKey(none, new Cert.DelegStaking(KEY, POOL)));
    assertEquals(
        "StakeCredentialInvalidVoteDelegation", stakeKey(none, new Cert.DelegStaking(KEY, VOTE)));
    assertEquals(
        "StakeCredentialInvalidVoteDelegation", stakeKey(none, new Cert.DelegStaking(KEY, BOTH)));
    // Through name(): the variant goes the same way.
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        PredicateMapping.name(
                rejected("x", new ConwayApplyTxErr.StakeKeyNotRegistered(CRED)),
                facts(none, new Cert.DelegStaking(KEY, POOL)))
            .full());
  }

  @Test
  void aSucceedingDeregistrationDoesNotHideTheDelegationThatFollowsIt() {
    // Fixtures 00100-00103: the credential IS registered, the unregistration succeeds, and the
    // delegation after it is what bean rejects. Upstream: Deleg.hs:274, harness name
    // StakeCredentialInvalidPoolDelegation.
    Set<Credential> registered = Set.of(KEY);
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        stakeKey(
            registered,
            new Cert.UnRegStaking(KEY, OptionalLong.empty()),
            new Cert.DelegStaking(KEY, POOL)));
    assertEquals(
        "StakeCredentialInvalidVoteDelegation",
        stakeKey(
            registered,
            new Cert.UnRegStaking(KEY, OptionalLong.empty()),
            new Cert.DelegStaking(KEY, VOTE)));
    // Registered at the start and delegated before the unregistration: nothing is rejected on the
    // credential, so bean's own name stays.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        stakeKey(
            registered,
            new Cert.DelegStaking(KEY, POOL),
            new Cert.UnRegStaking(KEY, OptionalLong.empty())));
  }

  @Test
  void deregisteringAnUnregisteredCredentialUsesStakeKeyNotRegistered() {
    // The unregistration is the rejected certificate; a later delegation does not rename it.
    assertEquals(
        "StakeKeyNotRegistered",
        stakeKey(Set.of(), new Cert.UnRegStaking(KEY, OptionalLong.empty())));
    assertEquals(
        "StakeKeyNotRegistered",
        stakeKey(
            Set.of(),
            new Cert.UnRegStaking(KEY, OptionalLong.empty()),
            new Cert.DelegStaking(KEY, POOL)));
  }

  @Test
  void aRegistrationInTheTransactionMakesALaterDelegationLegal() {
    // Registered by RegStaking or RegDeleg in the same transaction: the later delegation is fine,
    // and a second unregistration after the first is the rejected certificate.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        stakeKey(
            Set.of(),
            new Cert.RegStaking(KEY, OptionalLong.empty()),
            new Cert.DelegStaking(KEY, POOL)));
    assertEquals("bean:StakeKeyNotRegistered", stakeKey(Set.of(), new Cert.RegDeleg(KEY, BOTH, 0)));
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        stakeKey(
            Set.of(),
            new Cert.RegStaking(KEY, OptionalLong.empty()),
            new Cert.UnRegStaking(KEY, OptionalLong.empty()),
            new Cert.DelegStaking(KEY, POOL)));
  }

  @Test
  void stakeKeyNamingIgnoresOtherCredentialsAndSeparatesKeyFromScript() {
    // A certificate for another credential says nothing about this one.
    assertEquals(
        "bean:StakeKeyNotRegistered", stakeKey(Set.of(), new Cert.DelegStaking(OTHER, POOL)));
    assertEquals(
        "StakeCredentialInvalidVoteDelegation",
        stakeKey(
            Set.of(),
            new Cert.UnRegStaking(OTHER, OptionalLong.empty()),
            new Cert.DelegStaking(KEY, VOTE)));
    // A script credential is a different credential from the key hash with the same bytes: it is
    // neither the rejected one nor registered by the key's registration.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        stakeKey(Set.of(), new Cert.DelegStaking(Credential.scriptHash(H28), POOL)));
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        stakeKey(Set.of(Credential.scriptHash(H28)), new Cert.DelegStaking(KEY, POOL)));
    // No certificate at all: bean's own name.
    assertEquals("bean:StakeKeyNotRegistered", stakeKey(Set.of()));
    // The convenience form is the same as no registered account.
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        PredicateMapping.stakeKeyNotRegistered(CRED, List.of(new Cert.DelegStaking(KEY, POOL))));
  }

  @Test
  void newVariantsMapToTheirVocabularyNames() {
    assertEquals(
        "MissingRedeemers",
        PredicateMapping.structured(new ConwayApplyTxErr.MissingRedeemers(List.of()), List.of())
            .full());
    assertEquals(
        "MissingRequiredDatums",
        PredicateMapping.structured(
                new ConwayApplyTxErr.MissingRequiredDatums(List.of(), List.of()), List.of())
            .full());
    assertEquals(
        "NotAllowedSupplementalDatums",
        PredicateMapping.structured(
                new ConwayApplyTxErr.NotAllowedSupplementalDatums(List.of(), List.of()), List.of())
            .full());
    assertEquals(
        "ExtraRedeemers",
        PredicateMapping.structured(new ConwayApplyTxErr.ExtraneousRedeemers(List.of()), List.of())
            .full());
    assertEquals(
        "MissingCostModel",
        PredicateMapping.structured(new ConwayApplyTxErr.MissingCostModels(List.of()), List.of())
            .full());
    assertEquals(
        "PPViewHashesDontMatch",
        PredicateMapping.structured(
                new ConwayApplyTxErr.ScriptIntegrityHashMismatch(null, null), List.of())
            .full());
    assertEquals(
        "ScriptWitnessNotValidatingUTXOW",
        PredicateMapping.structured(
                new ConwayApplyTxErr.FailingNativeScripts(List.of()), List.of())
            .full());
    assertEquals(
        "ConflictingCommitteeUpdate",
        PredicateMapping.structured(
                new ConwayApplyTxErr.ConflictingCommitteeUpdate(List.of()), List.of())
            .full());
    assertEquals(
        "ProposalDepositIncorrect",
        PredicateMapping.structured(
                new ConwayApplyTxErr.GovernanceProposalDepositMismatch(1, 2), List.of())
            .full());
    assertEquals(
        "ExUnitsTooBigUTxO",
        PredicateMapping.structured(
                new ConwayApplyTxErr.ExecutionUnitsTooLarge(1, 2, 3, 4), List.of())
            .full());
  }

  @Test
  void textRulesNameThePredicateTheMessageStates() {
    assertEquals("WrongNetworkInTxBody", text("tx body on wrong network (1 != 0) in tx ab"));
    assertEquals(
        "WrongNetworkWithdrawal",
        text("withdrawal reward account on wrong network (1 != 0) in tx"));
    assertEquals(
        "ProposalReturnAccountDoesNotExist",
        text(
            "proposal return account is not registered (ProposalReturnAccountDoesNotExist) in tx"));
    assertEquals("ValueNotConservedUTxO", text("multi-asset not conserved for abc.def"));
    assertEquals(
        "ValueNotConservedUTxO",
        text("value not conserved (consumed 5 != produced 18446744073714351615) in tx ab"));
    assertEquals(
        "IncorrectDepositDRep",
        text("unreg_drep refund 110 exceeds ppDRepDeposit 100, so it cannot be the deposit any "
            + "reg_drep recorded (ConwayDRepIncorrectRefund) in tx ab"));
    assertEquals(
        "ExpirationEpochTooSmall",
        text("update_committee member expiration epoch 1 <= currentEpoch 9 "
            + "(ExpirationEpochTooSmall) in tx ab"));
    assertEquals(
        "MalformedProposal",
        text("parameter change sets protocol_param_update sets key 2 to 0 at protocol major 10 "
            + "(MalformedProposal) in tx ab"));
    assertEquals(
        "InsufficientCollateral",
        text("insufficient collateral: 1000000 * 100 < fee 42 * 150% in tx ab"));
    assertEquals(
        "MissingRedeemers",
        text("phase-2 evaluation error: missing redeemer Pointer[tag=SPEND, index=0] for script "
            + "ab in tx cd"));
    assertEquals(
        "UnspendableUTxONoDatumHash",
        text("phase-2 evaluation error: missing spending datum for Pointer[tag=SPEND, index=1] "
            + "in tx cd"));
    assertEquals(
        "InlineDatumsNotSupported",
        text("phase-2 evaluation error: CollectErrors [BadTranslation "
            + "(InlineDatumsNotSupported: TxOutFromInput ab)] for the PlutusV1 script of SPEND 0"));
    assertEquals(
        "ByronTxOutInContext",
        text("phase-2 evaluation error: CollectErrors [BadTranslation (ByronTxOutInContext: "
            + "TxOutFromInput ab)] for the PlutusV1 script of SPEND 0"));
    assertEquals("InvalidWitnessesUTXOW", text("invalid bootstrap witness signature in tx ab"));
    assertEquals("InvalidWitnessesUTXOW", text("invalid bootstrap witness shape in tx ab"));
    assertEquals(
        "MissingVerificationKeyWitnessesUTXOW",
        text("missing bootstrap witness for root abc and input def"));
    assertEquals(
        "ValidationTagMismatch/PassedUnexpectedly",
        text("declared is_valid=false disagrees with script-purpose verdict=true in tx ab"));
    assertEquals(
        "ValidationTagMismatch/FailedUnexpectedly",
        text("declared is_valid=true disagrees with script-purpose verdict=false in tx ab"));
  }

  @Test
  void aMessageThatNamesNoPredicateIsBeanText() {
    assertEquals("bean:text", text("phase-2 evaluation error: extraneous script witness abc"));
    assertEquals("bean:text", text("collected collateral must be non-negative, was -1"));
    assertEquals("bean:text", PredicateMapping.name(rejected(null, null), List.of()).full());
  }

  @Test
  void structuredWinsOverText() {
    assertEquals(
        "FeeTooSmallUTxO",
        PredicateMapping.name(
                rejected(
                    "tx body on wrong network (1 != 0)", new ConwayApplyTxErr.FeeTooSmall(2, 1)),
                List.of())
            .full());
  }

  @Test
  void acceptanceDecodeFailureAndExceptionsHaveTheirOwnNames() {
    assertEquals(
        "Accepted", PredicateMapping.name(of(Outcome.ACCEPTED, null, null), List.of()).full());
    assertEquals(
        "DecodingFailure",
        PredicateMapping.name(
                of(Outcome.DECODE_FAILURE, "malformed transaction: x", null), List.of())
            .full());
    assertEquals(
        "bean:Exception:IllegalStateException",
        PredicateMapping.name(
                of(Outcome.EXCEPTION, "boom", "java.lang.IllegalStateException"), List.of())
            .full());
    // The decode verdict is an Outcome, never a text rule: a REJECTED outcome whose message happens
    // to start like one is not bean's decode verdict and must not be named DecodingFailure.
    assertEquals("bean:text", text("malformed transaction: bad envelope"));
  }

  @Test
  void anUnsupportedFixtureIsNamedAndABuilderErrorNeverIs() {
    // A refusal by the adapter is a reported non-pass; a builder error is a tooling bug.
    assertEquals(
        "bean:Unsupported",
        PredicateMapping.name(of(Outcome.UNSUPPORTED, "x", null), new ArrayList<>()).full());
    assertThrows(
        IllegalStateException.class,
        () -> PredicateMapping.name(of(Outcome.BUILDER_ERROR, "x", null), new ArrayList<>()));
  }

  @Test
  void classificationDecisionsAreMappedAsTriaged() {
    // 00088 and 00280 are class (b): bean's error equals upstream's, only the vector's name
    // differs.
    assertTrue(PredicateMapping.UNMAPPED.contains("BadTranslation"));
    assertTrue(PredicateMapping.UNMAPPED.contains("BootstrapAddrAttrsTooBig"));
    assertFalse(PredicateMapping.VARIANTS.containsKey("BadTranslation"));
    assertFalse(PredicateMapping.VARIANTS.containsKey("BootstrapAddrAttrsTooBig"));
    // MalformedScripts is UTXOW Sum 16 (witnesses) only; the reference-script predicate (Sum 17,
    // 00151 and 00283) is the variant of its own that NDC-2 added, never a reuse of this entry.
    assertEquals("MalformedScriptWitnesses", PredicateMapping.VARIANTS.get("MalformedScripts"));
    assertEquals(
        "MalformedReferenceScripts", PredicateMapping.VARIANTS.get("MalformedReferenceScripts"));
  }

  // ---- matches(): the only place that decides "pass" -----------------------------------------

  private static final LedgerFixture.Expected PASS = new LedgerFixture.Pass();
  private static final LedgerFixture.Expected DECODING = new LedgerFixture.DecodingFailure();

  private static LedgerFixture.Expected fail(String predicate, String description) {
    return new LedgerFixture.Fail(predicate, description);
  }

  @Test
  void aPassFixtureMatchesOnlyAcceptance() {
    Named accepted = new Named(PredicateMapping.ACCEPTED, null);
    assertTrue(PredicateMapping.matches(PASS, Outcome.ACCEPTED, accepted));
    assertFalse(
        PredicateMapping.matches(PASS, Outcome.REJECTED, new Named("FeeTooSmallUTxO", null)));
    assertFalse(PredicateMapping.matches(PASS, Outcome.DECODE_FAILURE, accepted));
    assertFalse(PredicateMapping.matches(PASS, Outcome.EXCEPTION, accepted));
  }

  @Test
  void aFailFixtureNeverMatchesAcceptance() {
    Named accepted = new Named(PredicateMapping.ACCEPTED, null);
    assertFalse(
        PredicateMapping.matches(fail("FeeTooSmallUTxO", null), Outcome.ACCEPTED, accepted));
    // Even a (hypothetical) expectation of "Accepted" cannot be satisfied through a fail fixture.
    assertFalse(PredicateMapping.matches(fail("Accepted", null), Outcome.ACCEPTED, accepted));
  }

  @Test
  void aFailFixtureNeedsARejectionWithTheExpectedPredicate() {
    assertTrue(
        PredicateMapping.matches(
            fail("FeeTooSmallUTxO", null), Outcome.REJECTED, new Named("FeeTooSmallUTxO", null)));
    assertFalse(
        PredicateMapping.matches(
            fail("FeeTooSmallUTxO", null), Outcome.REJECTED, new Named("BadInputsUTxO", null)));
  }

  @Test
  void aTagMismatchMustAlsoCarryTheExpectedDescription() {
    Named failedUnexpectedly = new Named("ValidationTagMismatch", "FailedUnexpectedly");
    assertTrue(
        PredicateMapping.matches(
            fail("ValidationTagMismatch", "FailedUnexpectedly"),
            Outcome.REJECTED,
            failedUnexpectedly));
    assertFalse(
        PredicateMapping.matches(
            fail("ValidationTagMismatch", "PassedUnexpectedly"),
            Outcome.REJECTED,
            failedUnexpectedly));
    // No expected description: any description bean gives is accepted (upstream names the
    // predicate only).
    assertTrue(
        PredicateMapping.matches(
            fail("ValidationTagMismatch", null), Outcome.REJECTED, failedUnexpectedly));
    // An expected description that bean does not give at all is a mismatch.
    assertFalse(
        PredicateMapping.matches(
            fail("ValidationTagMismatch", "FailedUnexpectedly"),
            Outcome.REJECTED,
            new Named("ValidationTagMismatch", null)));
  }

  @Test
  void aDecodingFailureFixtureNeedsBeansDecodeVerdict() {
    Named decoding = new Named(PredicateMapping.DECODING_FAILURE, null);
    assertTrue(PredicateMapping.matches(DECODING, Outcome.DECODE_FAILURE, decoding));
    // A rule rejection that happens to be named DecodingFailure is not bean's decode verdict.
    assertFalse(PredicateMapping.matches(DECODING, Outcome.REJECTED, decoding));
    assertFalse(
        PredicateMapping.matches(
            DECODING, Outcome.ACCEPTED, new Named(PredicateMapping.ACCEPTED, null)));
  }

  @Test
  void anUnsupportedFixtureNeverMatchesAnyExpectation() {
    Named unsupported = new Named(PredicateMapping.UNSUPPORTED_NAME, null);
    assertFalse(PredicateMapping.matches(PASS, Outcome.UNSUPPORTED, unsupported));
    assertFalse(PredicateMapping.matches(DECODING, Outcome.UNSUPPORTED, unsupported));
    assertFalse(
        PredicateMapping.matches(fail("FeeTooSmallUTxO", null), Outcome.UNSUPPORTED, unsupported));
    assertFalse(
        PredicateMapping.matches(
            fail(PredicateMapping.UNSUPPORTED_NAME, null), Outcome.UNSUPPORTED, unsupported));
  }

  @Test
  void anExceptionOrAnUnmappedBeanNameNeverMatches() {
    Named thrown = new Named("bean:Exception:IllegalStateException", null);
    assertFalse(PredicateMapping.matches(PASS, Outcome.EXCEPTION, thrown));
    assertFalse(PredicateMapping.matches(DECODING, Outcome.EXCEPTION, thrown));
    assertFalse(PredicateMapping.matches(fail("FeeTooSmallUTxO", null), Outcome.EXCEPTION, thrown));
    // Even an expectation spelled like bean's own placeholder is not matched through a rejection
    // of a different name; a real vocabulary name is required.
    assertFalse(
        PredicateMapping.matches(
            fail("FeeTooSmallUTxO", null), Outcome.REJECTED, new Named("bean:text", null)));
    assertFalse(
        PredicateMapping.matches(
            fail("BadTranslation", null),
            Outcome.REJECTED,
            new Named("bean:BadTranslation", null)));
  }

  @Test
  void classBHarnessAliasesMatchExpectedVectorPredicatesWhileKeepingPrimaryRatchetNames() {
    PredicateMapping.Facts emptyFacts = new PredicateMapping.Facts(List.of(), Set.of());
    Observed badTranslation =
        rejected("past horizon", new ConwayApplyTxErr.BadTranslation(new byte[] {1}));
    assertEquals("bean:BadTranslation", PredicateMapping.name(badTranslation, emptyFacts).full());
    assertTrue(
        PredicateMapping.matches(
            fail("OutsideForecast", null), Outcome.REJECTED, badTranslation, emptyFacts));

    Observed unelected =
        rejected("unelected", new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of()));
    assertEquals("UnelectedCommitteeVoters", PredicateMapping.name(unelected, emptyFacts).full());
    assertTrue(
        PredicateMapping.matches(
            fail("VotersDoNotExist", null), Outcome.REJECTED, unelected, emptyFacts));

    Observed bootAttrs =
        rejected("boot attrs", new ConwayApplyTxErr.BootstrapAddrAttrsTooBig(List.of()));
    assertEquals(
        "bean:BootstrapAddrAttrsTooBig", PredicateMapping.name(bootAttrs, emptyFacts).full());
    assertTrue(
        PredicateMapping.matches(
            fail("OutputTooBigUTxO", null), Outcome.REJECTED, bootAttrs, emptyFacts));

    // NDC-12: a V1/V2 Conway-guard refusal matches the guard's own predicate; any other
    // translation failure keeps the OutsideForecast rename.
    Observed proposalGuard =
        rejected(
            "guard",
            new ConwayApplyTxErr.BadTranslation(new byte[] {(byte) 0x82, 0x0D, 0x00}));
    assertEquals("bean:BadTranslation", PredicateMapping.name(proposalGuard, emptyFacts).full());
    assertTrue(
        PredicateMapping.matches(
            fail("ProposalProceduresFieldNotSupported", null),
            Outcome.REJECTED,
            proposalGuard,
            emptyFacts));
    assertFalse(
        PredicateMapping.matches(
            fail("OutsideForecast", null), Outcome.REJECTED, proposalGuard, emptyFacts));
    assertFalse(
        PredicateMapping.matches(
            fail("VotingProceduresFieldNotSupported", null),
            Outcome.REJECTED,
            proposalGuard,
            emptyFacts));
  }
}
