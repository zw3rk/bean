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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link EntityPolicy}'s state machine (REVIEW M8, plan §2 decision 5, §5 MW1 row): at most {@link
 * FileBeaconLedger#MAX_ATTEMPTS_BEFORE_EXHAUSTED} attempts with backoff per {@code (type, beacon)};
 * auto-disable an entity on a shadow {@code MISMATCH} or two consecutive HTTP 5xx; re-enable
 * manually or after N clean shadow matches. MSD is never affected by anything in this class (plan
 * §2.5) — nothing here is wired to MSD's path by this freeze; it exists purely as policy state a
 * future caller (S2) consults for the three new entities.
 */
final class EntityPolicyTest {

  @TempDir Path tmp;

  private BeaconLedger ledger() {
    return new FileBeaconLedger(tmp.resolve("ledger"));
  }

  private static Clock fixedClock(Instant at) {
    return Clock.fixed(at, ZoneOffset.UTC);
  }

  /**
   * A {@link Clock} whose {@link #instant()} can be advanced mid-test — unlike {@link Clock#fixed},
   * this lets one test exercise {@link EntityPolicy#admit} both before and after a backoff window
   * elapses on the SAME {@link EntityPolicy} instance (review round-4, Low: see {@link
   * #admitProceedsOnceBackoffActuallyElapsesOnTheSameInstance}).
   */
  private static final class MutableClock extends Clock {
    private volatile Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advanceTo(Instant at) {
      this.now = at;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException("not needed by this test");
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void everyEntityStartsEnabled() {
    EntityPolicy policy = new EntityPolicy(ledger());
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      assertTrue(policy.isEnabled(kind), kind + " must start enabled");
    }
  }

  @Test
  void admitProceedsForAFreshBeacon() {
    EntityPolicy policy = new EntityPolicy(ledger());
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    assertEquals(EntityPolicy.Admission.PROCEED, policy.admit(beacon));
  }

  @Test
  void admitRefusesAnExhaustedBeaconEvenIfTheEntityIsEnabled() {
    BeaconLedger ledger = ledger();
    EntityPolicy policy = new EntityPolicy(ledger);
    Beacon beacon = new Beacon.CardanoTransactions(659, 14022599);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 1);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 2);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 3);
    assertEquals(EntityPolicy.Admission.BEACON_EXHAUSTED, policy.admit(beacon));
  }

  @Test
  void admitRefusesWhileBackoffHasNotElapsed() {
    BeaconLedger ledger = ledger();
    Instant t0 = Instant.parse("2026-10-04T00:00:00Z");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 1);
    EntityPolicy policy = new EntityPolicy(ledger, fixedClock(t0), attempt -> 30, 3);
    policy.recordAttemptStarted(beacon);
    assertEquals(EntityPolicy.Admission.BACKOFF, policy.admit(beacon));
  }

  @Test
  void admitProceedsOnceBackoffElapses() {
    // lastAttemptAt is process-lifetime-only, in-memory state (not persisted; see EntityPolicy's
    // class javadoc) — a restart never deadlocks a beacon in backoff. A later EntityPolicy instance
    // over the SAME ledger, with no memory of the earlier attempt's timestamp, models exactly that:
    // it sees only the ledger's attempt count (so it still knows a retry is in flight) but has no
    // backoff window to wait out, and so proceeds immediately.
    BeaconLedger ledger = ledger();
    Instant t0 = Instant.parse("2026-10-04T00:00:00Z");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 1);
    EntityPolicy afterRestart =
        new EntityPolicy(ledger, fixedClock(t0.plus(Duration.ofSeconds(31))), attempt -> 30, 3);
    assertEquals(EntityPolicy.Admission.PROCEED, afterRestart.admit(beacon));
  }

  @Test
  void admitProceedsOnceBackoffActuallyElapsesOnTheSameInstance() {
    // Review round-4 (Low): admitProceedsOnceBackoffElapses (above) builds a FRESH EntityPolicy
    // with no memory of recordAttemptStarted, so lastAttemptAt is empty there regardless of the
    // clock value -- its PROCEED result does not exercise admit()'s "clock.instant().isBefore
    // (eligibleAt) == false" branch at all; an implementation that returned BACKOFF whenever ANY
    // timestamp existed, ignoring elapsed time entirely, would still pass every pre-existing test.
    // This test keeps ONE EntityPolicy instance, a real recordAttemptStarted call, and a clock that
    // actually advances, to exercise that branch for real: BACKOFF before 30s, BACKOFF at 29s,
    // PROCEED at exactly 30s.
    BeaconLedger ledger = ledger();
    Instant t0 = Instant.parse("2026-10-04T00:00:00Z");
    MutableClock clock = new MutableClock(t0);
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 1);
    EntityPolicy policy = new EntityPolicy(ledger, clock, attempt -> 30, 3);
    policy.recordAttemptStarted(beacon);
    assertEquals(
        EntityPolicy.Admission.BACKOFF, policy.admit(beacon), "t0: backoff not yet elapsed");
    clock.advanceTo(t0.plusSeconds(29));
    assertEquals(EntityPolicy.Admission.BACKOFF, policy.admit(beacon), "t0+29s: still not elapsed");
    clock.advanceTo(t0.plusSeconds(30));
    assertEquals(
        EntityPolicy.Admission.PROCEED, policy.admit(beacon), "t0+30s: backoff has elapsed");
  }

  @Test
  void admitRefusesADisabledEntityRegardlessOfBeaconState() {
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.disable(SignedEntityKind.CARDANO_TRANSACTIONS, "test");
    Beacon beacon = new Beacon.CardanoTransactions(659, 14022599);
    assertEquals(EntityPolicy.Admission.ENTITY_DISABLED, policy.admit(beacon));
  }

  @Test
  void aShadowMismatchAutoDisablesTheEntity() {
    EntityPolicy policy = new EntityPolicy(ledger());
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
  }

  @Test
  void aSingle5xxDoesNotDisable() {
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS));
  }

  // twoConsecutive5xxAutoDisable (500, 503 -> disabled) removed: plan section 8 item 7 / REVIEW
  // round-4 (Medium) narrows the policy to exactly HTTP 500, not any 5xx, so that input would no
  // longer disable. Replaced by twoConsecutiveFiveHundredsAutoDisable (500, 500) and
  // fiveZeroThreeThenFiveHundredDoesNotAutoDisable (503, 500) below, which test the corrected
  // semantics directly instead of asserting the rejected behaviour.

  @Test
  void fiveZeroThreeThenFiveHundredDoesNotAutoDisable() {
    // Plan section 8 item 7 / REVIEW round-4 (Medium): only HTTP 500 counts toward the
    // two-consecutive auto-disable; 502/503/504 are counted for metrics only (MithrilMetrics'
    // SERVER_ERROR_5XX bucket), never for this policy decision -- REVIEW M8's own rationale is that
    // 500 is the aggregator's own rejection of an invalid signature (the only live negative
    // signal),
    // while 502/503/504 come from the edge/proxy during an outage and carry no information about
    // the message itself.
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 503);
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    assertTrue(
        policy.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS),
        "a 503 followed by a single 500 is only ONE real (counted) 500 -- must not disable");
  }

  @Test
  void twoConsecutiveFiveHundredsAutoDisable() {
    // Plan section 8 item 7 / REVIEW round-4 (Medium): two real, consecutive HTTP 500s (not any
    // 5xx) auto-disable.
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS));
  }

  @Test
  void aNonFiveHundredResetsTheConsecutiveCounter() {
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 202); // resets
    policy.onHttpStatus(SignedEntityKind.CARDANO_TRANSACTIONS, 500);
    assertTrue(
        policy.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS),
        "the reset must prevent two NON-consecutive 5xx from disabling the entity");
  }

  @Test
  void manualReenableLiftsAnAutoDisable() {
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    policy.enable(SignedEntityKind.CARDANO_DATABASE, "operator action");
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
  }

  @Test
  void nCleanShadowMatchesReenableWithoutManualAction() {
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 2);
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MATCH);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE), "1 of 2 required matches");
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MATCH);
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE), "2 of 2 required matches");
  }

  @Test
  void manualDisableIsNotLiftedByCleanShadowMatchesOnlyByManualEnable() {
    // Plan section 8 item 7: "N = 3 clean shadow matches re-enable an AUTOMATIC disable; a MANUAL
    // disable is lifted only manually." disable(kind, reason) called directly (never via
    // onHttpStatus/onShadowResult) is the MANUAL path -- N clean matches must never lift it,
    // however
    // many accumulate; only an explicit enable() call may.
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 2);
    SignedEntityKind kind = SignedEntityKind.CARDANO_DATABASE;
    policy.disable(kind, "operator: investigating a suspected builder bug");
    assertFalse(policy.isEnabled(kind));
    for (int i = 0; i < 10; i++) {
      policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    }
    assertFalse(
        policy.isEnabled(kind),
        "a MANUAL disable must stay disabled no matter how many clean shadow matches accumulate");
    policy.enable(kind, "operator: bug fixed, re-enabling manually");
    assertTrue(policy.isEnabled(kind), "a MANUAL disable is lifted by an explicit enable() call");
  }

  @Test
  void anAutomaticDisableIsStillLiftedByCleanShadowMatches() {
    // Companion to the MANUAL test above: an AUTO disable (via onHttpStatus or onShadowResult,
    // never
    // a direct disable() call) keeps its existing N-clean-matches auto-lift behaviour unchanged --
    // nCleanShadowMatchesReenableWithoutManualAction above already proves the MISMATCH-triggered
    // case; this proves the two-consecutive-500-triggered case too, since both are "automatic".
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 2);
    SignedEntityKind kind = SignedEntityKind.CARDANO_TRANSACTIONS;
    policy.onHttpStatus(kind, 500);
    policy.onHttpStatus(kind, 500);
    assertFalse(policy.isEnabled(kind));
    policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    assertTrue(
        policy.isEnabled(kind),
        "an AUTOMATIC (500-triggered) disable IS lifted by N clean matches");
  }

  @Test
  void aMismatchAfterReenableCanDisableAgain() {
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 1);
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MATCH);
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
  }

  @Test
  void aManualDisableOriginIsNotOverwrittenByALaterShadowMismatch() {
    // Supervisor review (this round, blocking, plan section 8 item 7): "a MANUAL disable is lifted
    // only manually". Before this fix, disableInternal unconditionally overwrote
    // EntityState.disableOrigin with whatever triggered the CURRENT call, so an already-manually-
    // disabled entity that later received a shadow MISMATCH (onShadowResult -> autoDisable ->
    // disableInternal(..., AUTOMATIC)) silently became AUTOMATIC -- and N subsequent clean shadow
    // matches then auto-re-enabled an entity an operator had deliberately taken offline.
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 2);
    SignedEntityKind kind = SignedEntityKind.CARDANO_DATABASE;
    policy.disable(kind, "operator: investigating a suspected builder bug");
    assertEquals(EntityPolicy.DisableOrigin.MANUAL, policy.disableOrigin(kind).orElseThrow());

    policy.onShadowResult(kind, ShadowComparator.Verdict.MISMATCH);
    assertFalse(policy.isEnabled(kind), "still disabled after the MISMATCH");
    assertEquals(
        EntityPolicy.DisableOrigin.MANUAL,
        policy.disableOrigin(kind).orElseThrow(),
        "a shadow MISMATCH must never downgrade an existing MANUAL disable to AUTOMATIC");

    for (int i = 0; i < 10; i++) {
      policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    }
    assertFalse(
        policy.isEnabled(kind),
        "the origin must still read MANUAL, so no number of clean matches may re-enable it");
    assertEquals(EntityPolicy.DisableOrigin.MANUAL, policy.disableOrigin(kind).orElseThrow());

    policy.enable(kind, "operator: bug fixed, re-enabling manually");
    assertTrue(policy.isEnabled(kind), "an explicit enable() call still lifts it");
  }

  @Test
  void aManualDisableOriginIsNotOverwrittenByTwoLaterConsecutive500s() {
    // Companion to the MISMATCH case above: two consecutive HTTP 500s is the OTHER automatic
    // trigger (onHttpStatus -> autoDisable -> disableInternal(..., AUTOMATIC)); it must likewise
    // never downgrade an existing MANUAL disable to AUTOMATIC.
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 2);
    SignedEntityKind kind = SignedEntityKind.CARDANO_TRANSACTIONS;
    policy.disable(kind, "operator: investigating a suspected builder bug");
    assertEquals(EntityPolicy.DisableOrigin.MANUAL, policy.disableOrigin(kind).orElseThrow());

    policy.onHttpStatus(kind, 500);
    policy.onHttpStatus(kind, 500);
    assertFalse(policy.isEnabled(kind), "still disabled after the two consecutive 500s");
    assertEquals(
        EntityPolicy.DisableOrigin.MANUAL,
        policy.disableOrigin(kind).orElseThrow(),
        "two consecutive HTTP 500s must never downgrade an existing MANUAL disable to AUTOMATIC");

    for (int i = 0; i < 10; i++) {
      policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    }
    assertFalse(
        policy.isEnabled(kind),
        "the origin must still read MANUAL, so no number of clean matches may re-enable it");
  }

  @Test
  void cleanMatchesBankedBeforeAFiveHundredDisableDoNotCarryOverTheReenable() {
    // Supervisor review (round 2): 5 MATCHes, then 2 consecutive 500s (entity disabled), then 1
    // MATCH must NOT re-enable — the clean-match count banked before the 500 disable must not carry
    // over, the same way a MISMATCH already resets it. Only disable() resetting the counter (not
    // just the MISMATCH branch) makes this true for every path that can disable an entity.
    // Round-4: the two 5xx are now exactly 500 (plan section 8 item 7 / REVIEW round-4 (Medium):
    // only HTTP 500 counts toward the auto-disable threshold -- 503 would no longer trigger it).
    EntityPolicy policy = new EntityPolicy(ledger(), Clock.systemUTC(), a -> 30, 3);
    SignedEntityKind kind = SignedEntityKind.CARDANO_TRANSACTIONS;
    for (int i = 0; i < 5; i++) {
      policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    }
    assertTrue(policy.isEnabled(kind), "5 matches alone must never disable an entity");
    policy.onHttpStatus(kind, 500);
    policy.onHttpStatus(kind, 500);
    assertFalse(policy.isEnabled(kind), "two consecutive HTTP 500s must disable the entity");
    policy.onShadowResult(kind, ShadowComparator.Verdict.MATCH);
    assertFalse(
        policy.isEnabled(kind),
        "1 fresh match after a 500 disable must not re-enable; banked pre-disable matches must not"
            + " carry over");
  }

  @Test
  void msdIsExemptFromTwoConsecutiveFiveHundredsAutoDisable() {
    // Supervisor review (round 3, #2): plan §2 decision 5 ("MSD and forging are never
    // affected") was only javadoc, relying on no caller ever invoking this policy for MSD. Make it
    // true in code: the same two-consecutive-500 sequence that disables every other entity
    // (twoConsecutiveFiveHundredsAutoDisable above) must be a no-op for MSD.
    EntityPolicy policy = new EntityPolicy(ledger());
    SignedEntityKind msd = SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
    policy.onHttpStatus(msd, 500);
    policy.onHttpStatus(msd, 500);
    assertTrue(
        policy.isEnabled(msd), "plan §2.5: two consecutive HTTP 500s must never disable MSD");
    assertEquals(
        EntityPolicy.Admission.PROCEED,
        policy.admit(new Beacon.MithrilStakeDistribution(659)),
        "admit() must never return ENTITY_DISABLED for MSD");
  }

  @Test
  void msdIsExemptFromShadowMismatchAutoDisable() {
    // Supervisor review (this round, #2): the shadow-MISMATCH path (aShadowMismatchAutoDisables
    // TheEntity above) must likewise be a no-op for MSD.
    EntityPolicy policy = new EntityPolicy(ledger());
    SignedEntityKind msd = SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
    policy.onShadowResult(msd, ShadowComparator.Verdict.MISMATCH);
    assertTrue(policy.isEnabled(msd), "plan §2.5: a shadow MISMATCH must never disable MSD");
    assertEquals(
        EntityPolicy.Admission.PROCEED,
        policy.admit(new Beacon.MithrilStakeDistribution(659)),
        "admit() must never return ENTITY_DISABLED for MSD");
  }

  @Test
  void msdIsExemptFromManualDisableToo() {
    // Supervisor review (this round, #2): "or disable(MSD, ...)" -- a direct manual call must also
    // be a no-op, not only the two automatic paths above.
    EntityPolicy policy = new EntityPolicy(ledger());
    SignedEntityKind msd = SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
    policy.disable(msd, "test: an operator mistakenly targets MSD");
    assertTrue(policy.isEnabled(msd), "plan §2.5: MSD can never be disabled, manually or not");
  }

  @Test
  void disablingOneEntityNeverAffectsAnother() {
    EntityPolicy policy = new EntityPolicy(ledger());
    policy.onShadowResult(SignedEntityKind.CARDANO_DATABASE, ShadowComparator.Verdict.MISMATCH);
    assertFalse(policy.isEnabled(SignedEntityKind.CARDANO_DATABASE));
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION));
    assertTrue(policy.isEnabled(SignedEntityKind.CARDANO_TRANSACTIONS));
    assertTrue(
        policy.isEnabled(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION),
        "plan §2.5: MSD and forging are never affected");
  }
}
