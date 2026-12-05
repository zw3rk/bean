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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ledger.HeaderState;
import com.zw3rk.bean.consensus.ledger.LedgerView;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.ledger.LiveLedgerContract;
import com.zw3rk.bean.consensus.ledger.Tip;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.UtxoPin;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S3 (fold-l0): the S1 contract kit against the {@link TrackerLiveLedger} — the same 14 tests
 * the fake passes, now over a real from-genesis tracker stack in the default posture (typed
 * priors off), including the concurrent point-consistency test — plus the S3 extras: the
 * digest-equality test (adapter digest = digest from direct tracker reads, and across a
 * rollback), the per-block read-equality test, the epoch-boundary test (seeded stack: the live
 * epoch ticks, past-point views keep their point's epoch), the journal/priors agreement test,
 * the M1 lock-order tests and the unfed-monitor ({@code --peers}) sentinel test.
 */
final class TrackerLiveLedgerContractTest extends LiveLedgerContract {

  @TempDir Path dir;

  @Override
  public Fixture fixture(int k) {
    return new TrackerFixture(TrackerLiveLedgerFixtures.Stack.open(dir, k));
  }

  /** The kit fixture: a fresh real stack per test, seeded at kit slot 0. */
  static final class TrackerFixture implements LiveLedgerContract.Fixture {
    private final TrackerLiveLedgerFixtures.Stack stack;

    TrackerFixture(TrackerLiveLedgerFixtures.Stack stack) {
      this.stack = stack;
    }

    @Override
    public LiveLedger ledger() {
      return stack.ledger();
    }

    @Override
    public <T> T underWriterLock(Supplier<T> body) {
      return stack.ordering().underOrderingLock(body);
    }

    @Override
    public List<Long> componentSlots(LedgerView view) {
      return List.of(view.header().lastFoldedSlot(), view.utxo().slot());
    }

    @Override
    public LedgerPoint pointAt(long slot) {
      return TrackerLiveLedgerFixtures.pointAt(slot);
    }

    @Override
    public PreDecodedBlock blockAt(long slot) {
      return TrackerLiveLedgerFixtures.blockAt(stack, slot);
    }

    @Override
    public LedgerView viewAtRecent(LiveLedger l, int salt) {
      long kitTip = l.tip().point().slot() - 1;
      long kitSlot = Math.max(0, kitTip - (salt % 3));
      return l.viewAt(pointAt(kitSlot)).orElse(null);
    }
  }

  // ---- S3: digest equality per block and across a rollback ----

  @Test
  void adapterDigestEqualsDirectReadsPerBlockAndSurvivesARollback() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      var ledger = stack.ledger();
      byte[][] atTip = new byte[6][];
      for (long s = 0; s <= 5; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
        LedgerPoint tip = TrackerLiveLedgerFixtures.pointAt(s);
        assertEquals(tip, ledger.tip().point(), "tip tracks the applies");
        try (LedgerView view = ledger.atTip()) {
          atTip[(int) s] = view.digest();
          assertArrayEquals(
              directDigest(stack, tip), atTip[(int) s], "adapter digest = direct digest at " + s);
        }
      }
      ledger.rollbackTo(TrackerLiveLedgerFixtures.pointAt(2));
      assertEquals(TrackerLiveLedgerFixtures.pointAt(2), ledger.tip().point());
      try (LedgerView view = ledger.atTip()) {
        assertArrayEquals(atTip[2], view.digest(), "the rollback restores the point's digest");
        assertArrayEquals(
            directDigest(stack, ledger.tip().point()),
            view.digest(),
            "direct reads agree after the rollback");
      }
      for (long s = 3; s <= 5; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      try (LedgerView view = ledger.atTip()) {
        assertArrayEquals(atTip[5], view.digest(), "re-applying restores the tip digest");
      }
    }
  }

  /** The digest recomputed from direct tracker reads (independent of the view capture). */
  private static byte[] directDigest(TrackerLiveLedgerFixtures.Stack stack, LedgerPoint point) {
    long epoch = stack.tracker().currentEpoch();
    HeaderState header = stack.monitor().headerStateAt(point).orElse(null);
    var gov = stack.governance().pointState(point).orElseThrow();
    OptionalLong treasury = stack.tracker().treasuryInEpoch(epoch);
    byte[] utxo;
    try (UtxoPin pin = stack.sink().pin(point).orElseThrow()) {
      utxo = pin.wholeCbor();
    }
    return TrackerLiveLedger.digestOf(
        new TrackerLiveLedger.DigestInputs(
            point, epoch, treasury, header, gov.govState(), gov.delegationState(), utxo));
  }

  // ---- S3: every adapter read equals the direct tracker read, per block ----

  @Test
  void adapterReadsEqualDirectReadsPerBlock() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      var ledger = stack.ledger();
      List<Credential> noCreds = List.of();
      List<String> noPools = List.of();
      for (long s = 0; s <= 5; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
        LedgerPoint tip = TrackerLiveLedgerFixtures.pointAt(s);
        try (LedgerView view = ledger.atTip()) {
          assertEquals(tip, view.point());
          assertEquals(stack.tracker().currentEpoch(), view.epoch());
          assertEquals(
              stack.monitor().headerStateAt(tip).orElseThrow(), view.header(), "header at " + s);
          assertEquals(
              stack.tracker().treasuryInEpoch(view.epoch()), view.treasury(), "treasury at " + s);
          var gov = stack.governance().pointState(tip).orElseThrow();
          assertArrayEquals(
              GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState()),
              GovStateCheckpointCodec.encode(view.govState(), view.voteDelegation()),
              "governance at " + s);
          // The UTxO handle is point-keyed: its slot names the point, and its bytes flow
          // into the digest (compared in the digest test). Non-empty UTxO byte coverage with
          // funded fixtures is S8's D-test territory.
          assertEquals(tip.slot(), view.utxo().slot(), "utxo handle at " + s);
          assertEquals(
              stack.tracker().lookupAt(tip, noCreds).orElseThrow(), view.accounts(noCreds));
          assertEquals(
              stack.tracker().certStateAt(tip, noCreds, noPools).orElseThrow(),
              view.certState(noCreds, noPools));
          assertEquals(
              ConstitutionalCommitteeState.UNKNOWN, view.committee(), "S3: unwired, honestly");
          assertThrows(
              LiveLedger.StateUnavailable.class,
              view::protocolParams,
              "S3: no point-addressed pparams source");
        }
      }
    }
  }

  // ---- S3: the epoch boundary (seeded stack) ----

  @Test
  void epochBoundaryTicksTheLiveEpochAndKeepsPastViewsPointPinned() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      var ledger = stack.ledger();
      for (long s = 0; s <= 2; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      assertEquals(0, ledger.tip().epoch(), "seeded stack folds epoch 0");
      long boundarySlot = stack.epochs().firstSlotOf(1);
      LedgerPoint boundaryPoint = TrackerLiveLedgerFixtures.boundaryPoint(boundarySlot);
      ledger.apply(TrackerLiveLedgerFixtures.boundaryBlockAt(stack, boundarySlot));
      assertEquals(boundaryPoint, ledger.tip().point());
      assertEquals(1, ledger.tip().epoch(), "the boundary ticked the live epoch");
      assertEquals(1, ledger.currentEpoch());
      try (LedgerView tip = ledger.atTip()) {
        assertEquals(1, tip.epoch());
        assertEquals(
            stack.tracker().treasuryInEpoch(1), tip.treasury(), "treasury in force for epoch 1");
        assertArrayEquals(
            directDigest(stack, boundaryPoint), tip.digest(), "digest pins the tip's epoch");
      }
      // A pre-boundary point keeps its own epoch with an honestly empty treasury: only the
      // live epoch has a point-addressed treasury in S3.
      LedgerPoint before = TrackerLiveLedgerFixtures.pointAt(2);
      byte[] retaken;
      try (LedgerView v = ledger.viewAt(before).orElseThrow()) {
        assertEquals(0, v.epoch(), "the view answers for its point's epoch, not the live one");
        assertEquals(OptionalLong.empty(), v.treasury());
        retaken = v.digest();
      }
      try (LedgerView v = ledger.viewAt(before).orElseThrow()) {
        assertArrayEquals(retaken, v.digest(), "the past-point digest is a function of the point");
      }
      // A rollback across the boundary restores epoch 0; re-applying re-ticks to 1.
      ledger.rollbackTo(before);
      assertEquals(before, ledger.tip().point());
      assertEquals(0, ledger.tip().epoch());
      ledger.apply(TrackerLiveLedgerFixtures.boundaryBlockAt(stack, boundarySlot));
      assertEquals(1, ledger.tip().epoch());
      try (LedgerView tip = ledger.atTip()) {
        assertArrayEquals(directDigest(stack, boundaryPoint), tip.digest());
      }
    }
  }

  // ---- S3: the journal gate agrees with typed priors on ----

  @Test
  void retainedWindowAgreesWithTypedPriorsOn() throws Exception {
    // Typed priors stay on here (the LocalStateQuery-serving posture): the journal keeps the
    // same frames, so the adapter's journal gate must name exactly the priors-gated list.
    try (TrackerLiveLedgerFixtures.Stack stack =
        TrackerLiveLedgerFixtures.Stack.openWithPriors(dir, 8)) {
      var ledger = stack.ledger();
      for (long s = 1; s <= 5; s++) {
        ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      for (long s = 0; s <= 6; s++) {
        LedgerPoint p = TrackerLiveLedgerFixtures.pointAt(s);
        assertEquals(
            stack.tracker().retainedPoints().contains(p),
            ledger.canRollbackTo(p),
            "journal gate agrees with the priors-gated list at kit slot " + s);
      }
      try (LedgerView v = ledger.viewAt(TrackerLiveLedgerFixtures.pointAt(5)).orElseThrow()) {
        assertEquals(TrackerLiveLedgerFixtures.pointAt(5), v.point());
      }
    }
  }

  // ---- S3: M1 lock order ----

  @Test
  void viewAtUnderTheOrderingLockIsReentrant() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      var ledger = stack.ledger();
      ledger.apply(TrackerLiveLedgerFixtures.blockAt(stack, 1));
      LedgerPoint tip = TrackerLiveLedgerFixtures.pointAt(1);
      // R2 runs under the lock; calling it while already holding the lock must nest, not wedge.
      LedgerView nested =
          stack.ordering().underOrderingLock(() -> ledger.viewAt(tip).orElseThrow());
      try (LedgerView v = nested) {
        assertEquals(tip, v.point());
      }
      assertFalse(stack.ordering().isOrderingHeldByCurrentThread());
    }
  }

  @Test
  void publishOutsideTheOrderingLockTripsTheDebugCheck() throws Exception {
    // The debug-mode half of the §2.3 lock order: the publisher asserts it runs under the
    // ordering lock. (Gradle enables assertions on the test JVMs.)
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      assertThrows(
          AssertionError.class,
          () ->
              stack
                  .publisher()
                  .applyBlock(
                      TrackerLiveLedgerFixtures.pointAt(1),
                      TrackerLiveLedgerFixtures.rawBlock(1)));
    }
  }

  // ---- S3: the unfed monitor (--peers in L0) ----

  @Test
  void unfedMonitorYieldsSentinelTipAndUnavailableHeader() throws Exception {
    // On --peers the header monitor is never fed (M3): bodies apply, headers do not.
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      var ledger = stack.ledger();
      LedgerPoint tip = TrackerLiveLedgerFixtures.pointAt(1);
      stack
          .ordering()
          .applyDecoded(
              PreDecodedBlock.reDecode(tip, TrackerLiveLedgerFixtures.rawBlock(1), List.of()));
      Tip published = ledger.tip();
      assertEquals(tip, published.point());
      assertEquals(TipPublisher.UNAVAILABLE_HEADER, published.header());
      try (LedgerView view = ledger.atTip()) {
        assertEquals(tip, view.point());
        assertThrows(LiveLedger.StateUnavailable.class, view::header);
        // Every other component still answers: only the header is unavailable.
        assertTrue(view.utxo().slot() >= 0);
      }
      assertTrue(ledger.viewAt(tip).isPresent(), "views work, header aside");
    }
  }
}
