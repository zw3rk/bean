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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * CON4-1: {@code EbFoldingBlockSink.observeCertificate} caches VALID verdicts in {@code
 * LeiosCertObservation} across rollbacks while {@code LeiosSeatEvidenceBook.rollbackAbove} evicts
 * the recorded seat evidence, so re-adopting a rolled-back {@code CertRB} within the cache skipped
 * re-recording its seat evidence.
 *
 * <p>Rule: {@code rollbackAbove(slot)} evicts cached observations with {@code key.slot() > slot}
 * (and {@code clear()} drops them all), so a re-adopted block re-runs verification and restores its
 * evidence. Entries at or below the rollback slot stay cached.
 */
final class Regression_CON4_1_cert_observation_rollback {

  private static Supplier<CertVerdict> countingValid(AtomicInteger checks) {
    return () -> {
      checks.incrementAndGet();
      return CertVerdict.VALID;
    };
  }

  /**
   * A rolled-back block re-adopted afterwards is verified again: the evidence its verification
   * records is restored instead of silently staying forgotten.
   */
  @Test
  void aRolledBackBlockIsVerifiedAgainOnReAdoption() {
    LeiosCertObservation obs = new LeiosCertObservation();
    AtomicInteger checks = new AtomicInteger();

    assertEquals(CertVerdict.VALID, obs.observe("ab", 10L, countingValid(checks)));
    assertEquals(1, checks.get(), "first sighting verifies");
    // Positive control: re-observing without a rollback is still a cache hit.
    assertEquals(CertVerdict.VALID, obs.observe("ab", 10L, countingValid(checks)));
    assertEquals(1, checks.get(), "no rollback, no re-verification");

    // The adversarial case: roll back past the block, then re-adopt it.
    obs.rollbackAbove(5L);
    assertEquals(CertVerdict.VALID, obs.observe("ab", 10L, countingValid(checks)));
    assertEquals(2, checks.get(), "rolled-back entry must re-run verification");
    assertEquals(2, obs.verifiedCount(), "and the re-verification is counted");
  }

  /** Entries at or below the rollback slot survive: only the rolled-back suffix is forgotten. */
  @Test
  void entriesAtOrBelowTheRollbackSlotStayCached() {
    LeiosCertObservation obs = new LeiosCertObservation();
    AtomicInteger checks = new AtomicInteger();

    assertEquals(CertVerdict.VALID, obs.observe("kept", 5L, countingValid(checks)));
    assertEquals(CertVerdict.VALID, obs.observe("dropped", 6L, countingValid(checks)));
    assertEquals(2, checks.get());

    obs.rollbackAbove(5L);

    assertEquals(CertVerdict.VALID, obs.observe("kept", 5L, countingValid(checks)));
    assertEquals(2, checks.get(), "slot 5 is not above the rollback to 5");
    assertEquals(CertVerdict.VALID, obs.observe("dropped", 6L, countingValid(checks)));
    assertEquals(3, checks.get(), "slot 6 was rolled back and re-verifies");
  }

  /** A rollback to genesis clears the cache outright. */
  @Test
  void clearDropsEveryEntry() {
    LeiosCertObservation obs = new LeiosCertObservation();
    AtomicInteger checks = new AtomicInteger();

    assertEquals(CertVerdict.VALID, obs.observe("ab", 10L, countingValid(checks)));
    assertEquals(1, checks.get());

    obs.clear();

    assertEquals(CertVerdict.VALID, obs.observe("ab", 10L, countingValid(checks)));
    assertEquals(2, checks.get(), "cleared entry re-verifies");
  }

  /**
   * Malformed entries record a structural fact, not a skipped verification: rollbacks keep them
   * (only {@code clear()} drops them, and then they are counted again on re-report).
   */
  @Test
  void malformedEntriesSurviveRollbacks() {
    LeiosCertObservation obs = new LeiosCertObservation();

    assertEquals(true, obs.malformed("ab", "test inconsistency"));
    obs.rollbackAbove(0L);
    assertEquals(
        false, obs.malformed("ab", "test inconsistency"), "still remembered, counted once");
    assertEquals(1, obs.malformedCount());
    obs.clear();
    assertEquals(
        true, obs.malformed("ab", "test inconsistency"), "clear drops even structural entries");
    assertEquals(2, obs.malformedCount(), "re-reported after the clear");
  }
}
