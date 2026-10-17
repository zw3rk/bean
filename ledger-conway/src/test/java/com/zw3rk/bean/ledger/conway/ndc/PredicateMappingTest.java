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
        err);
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
        null);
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
    // BadTranslation is NOT renamed OutsideForecast: upstream raises OutsideForecast from a phase-1
    // UTXO rule bean lacks (validateOutsideForecast); bean's phase-2 error must stay visible.
    assertEquals(
        "bean:BadTranslation",
        PredicateMapping.structured(new ConwayApplyTxErr.BadTranslation(new byte[] {1}), List.of())
            .full());
    assertEquals(
        "bean:DRepNotRegistered",
        PredicateMapping.structured(
                new ConwayApplyTxErr.DRepNotRegistered(new ConwayApplyTxErr.Cred(0, H28)),
                List.of())
            .full());
  }

  @Test
  void stakeKeyNotRegisteredIsNamedFromTheTransactionsOwnCertificates() {
    Credential key = Credential.keyHash(H28);
    Credential other = Credential.keyHash(H28B);
    ConwayApplyTxErr.Cred cred = new ConwayApplyTxErr.Cred(0, H28);
    Cert.Delegatee pool = new Cert.Delegatee.Stake(H28B);
    Cert.Delegatee vote = new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain());
    Cert.Delegatee both = new Cert.Delegatee.StakeVote(H28B, new Cert.DRep.AlwaysAbstain());

    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        PredicateMapping.stakeKeyNotRegistered(cred, List.of(new Cert.DelegStaking(key, pool))));
    assertEquals(
        "StakeCredentialInvalidVoteDelegation",
        PredicateMapping.stakeKeyNotRegistered(cred, List.of(new Cert.DelegStaking(key, vote))));
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        PredicateMapping.stakeKeyNotRegistered(cred, List.of(new Cert.RegDeleg(key, both, 0))));
    // A certificate for another credential says nothing about this one.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        PredicateMapping.stakeKeyNotRegistered(cred, List.of(new Cert.DelegStaking(other, pool))));
    // A script credential is a different credential from the key hash with the same bytes.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        PredicateMapping.stakeKeyNotRegistered(
            cred, List.of(new Cert.DelegStaking(Credential.scriptHash(H28), pool))));
    // Deregistering is bean's own, unambiguous use of the variant.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        PredicateMapping.stakeKeyNotRegistered(
            cred, List.of(new Cert.UnRegStaking(key, OptionalLong.empty()))));
    // Certificates apply in order: when a deregistration (or registration) of the credential comes
    // first, that is what bean rejected, and a later delegation does not rename it.
    assertEquals(
        "bean:StakeKeyNotRegistered",
        PredicateMapping.stakeKeyNotRegistered(
            cred,
            List.of(
                new Cert.UnRegStaking(key, OptionalLong.empty()),
                new Cert.DelegStaking(key, pool))));
    assertEquals(
        "bean:StakeKeyNotRegistered",
        PredicateMapping.stakeKeyNotRegistered(
            cred,
            List.of(
                new Cert.RegStaking(key, OptionalLong.empty()), new Cert.DelegStaking(key, pool))));
    // A certificate for another credential in front does not stop the scan.
    assertEquals(
        "StakeCredentialInvalidVoteDelegation",
        PredicateMapping.stakeKeyNotRegistered(
            cred,
            List.of(
                new Cert.UnRegStaking(other, OptionalLong.empty()),
                new Cert.DelegStaking(key, vote))));
    assertEquals(
        "bean:StakeKeyNotRegistered", PredicateMapping.stakeKeyNotRegistered(cred, List.of()));
    // Through name(): the variant goes the same way.
    assertEquals(
        "StakeCredentialInvalidPoolDelegation",
        PredicateMapping.name(
                rejected("x", new ConwayApplyTxErr.StakeKeyNotRegistered(cred)),
                List.of(new Cert.DelegStaking(key, pool)))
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
  void toolingOutcomesNeverGetAName() {
    assertThrows(
        IllegalStateException.class,
        () -> PredicateMapping.name(of(Outcome.UNSUPPORTED, "x", null), new ArrayList<>()));
    assertThrows(
        IllegalStateException.class,
        () -> PredicateMapping.name(of(Outcome.BUILDER_ERROR, "x", null), new ArrayList<>()));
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
}
