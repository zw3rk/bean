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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The shared targeted-fetch budget: one certified EB gets ONE budget, spent across both fold sinks.
 *
 * <p>These pin the coordination rules directly, at the seam. {@link
 * Regression_closure_verdict_scoped_to_one_composite_application} pins the same thing end to end
 * through two real {@code EbFoldingBlockSink}s inside a {@code CompositeBlockSink}.
 */
final class LeiosSharedClosureBudgetTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] EB_A = filled(32, 0x0E);
  private static final byte[] EB_B = filled(32, 0xAA);
  private static final LedgerPoint CERT_1 = new LedgerPoint(111, filled(32, 0x11));
  private static final LedgerPoint CERT_2 = new LedgerPoint(222, filled(32, 0x22));

  /**
   * A dial that counts how many times it was actually asked, and answers from the {@code
   * succeedFrom}-th ask onwards — the observed flaky peer, silent for a while and then serving.
   */
  private static final class CountingDial implements EbFoldingBlockSink.ClosureFetcher {
    final AtomicInteger dials = new AtomicInteger();
    volatile int succeedFrom = Integer.MAX_VALUE;

    @Override
    public boolean fetch(long announceSlot, byte[] ebHash) {
      return dials.incrementAndGet() >= succeedFrom;
    }
  }

  @Test
  void theFirstSinkKeepsAllOfItsOwnAttempts() {
    // The budget is the fold sink's FULL attempt count, not one round. A sink's 2nd and 3rd
    // attempts exist so a closure that lands late can still be folded; suppressing them would trade
    // one bug for a worse one. Counted against EbFoldingBlockSink's own loop bound on purpose —
    // measuring the budget against itself would pass however small the budget got.
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS; attempt++) {
      assertFalse(budget.fetch(100L, EB_A, CERT_1));
    }
    assertEquals(
        EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        dial.dials.get(),
        "every attempt of the FIRST sink's obtain loop must still reach the network");
  }

  @Test
  void theSharedBudgetIsExactlyOneSinksObtainLoop() {
    // Anything smaller eats the first sink's retries; anything larger lets the second sink dial.
    assertEquals(
        EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE,
        "one certified EB is entitled to one fold sink's worth of rounds, shared");
  }

  @Test
  void theSecondSinkIsServedTheSpentBudgetsVerdictWithoutDialling() {
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      budget.fetch(100L, EB_A, CERT_1); // the UTxO sink's obtain loop
    }
    int afterFirstSink = dial.dials.get();
    // Now the peer would answer — but the budget for this certified EB is spent, and the σ sink
    // must NOT run a second campaign against it. That is the live split: σ obtained a closure the
    // UTxO half had already given up on, and the two ledger halves folded different things.
    dial.succeedFrom = 1;
    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      assertFalse(
          budget.fetch(100L, EB_A, CERT_1),
          "the second sink reads the standing verdict, not a fresh one");
    }
    assertEquals(afterFirstSink, dial.dials.get(), "the second sink dialled nothing");
  }

  @Test
  void anObtainedVerdictIsSharedToo() {
    // Both outcomes are shared, not only the failure: the σ sink reads what the budget decided.
    CountingDial dial = new CountingDial();
    dial.succeedFrom = LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; // the last round serves
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    boolean last = false;
    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      last = budget.fetch(100L, EB_A, CERT_1);
    }
    assertTrue(last, "the first sink's last round obtained it");
    dial.succeedFrom = Integer.MAX_VALUE; // the peer went away in between
    assertTrue(
        budget.fetch(100L, EB_A, CERT_1),
        "the second sink reads the standing verdict, which is obtained");
    assertEquals(
        LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE, dial.dials.get(), "and dialled nothing");
  }

  @Test
  void twoEbsAnnouncedAtTheSameSlotDoNotShareABudget() {
    // Key-composition guard. The announce slot is NOT a closure identity: a slot battle, an
    // equivocating announcer or two announcing RBs on competing branches all put two distinct EBs
    // at one announce slot, and keying by the slot would hand one EB's verdict — and so one EB's
    // transactions — to the other. Same certifying point on purpose, so ONLY the EB hash separates
    // the two campaigns.
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      budget.fetch(100L, EB_A, CERT_1);
    }
    dial.dials.set(0);
    budget.fetch(100L, EB_B, CERT_1);
    assertEquals(1, dial.dials.get(), "a DIFFERENT EB at the same announce slot dials for itself");
  }

  @Test
  void aDifferentCertifyingPointDialsAgain() {
    // The verdict is scoped to ONE composite application. A later block asking about the same EB is
    // a new opportunity, and must not inherit the earlier block's "unobtainable".
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      budget.fetch(100L, EB_A, CERT_1);
    }
    dial.dials.set(0);
    budget.fetch(100L, EB_A, CERT_2);
    assertEquals(1, dial.dials.get(), "a different certifying point is a fresh budget");
  }

  @Test
  void aRollbackDiscardsTheVerdict() {
    // A CertRB re-presented after a rollback is a genuinely new opportunity — the branch changed,
    // and so may the peers holding the closure.
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      budget.fetch(100L, EB_A, CERT_1);
    }
    dial.dials.set(0);
    assertEquals(0, dial.dials.get());
    budget.fetch(100L, EB_A, CERT_1);
    assertEquals(0, dial.dials.get(), "still spent before the rollback");

    budget.rollbackTo(90L);
    budget.fetch(100L, EB_A, CERT_1);
    assertEquals(1, dial.dials.get(), "the rollback discarded the verdict — dial again");
  }

  @Test
  void withoutACertifyingPointNothingIsShared() {
    // The point-less overload has no composite application to scope a verdict to (the boot replay's
    // own resolver, and every pre-existing composition, take this path): pass straight through.
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int i = 0; i < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE + 2; i++) {
      budget.fetch(100L, EB_A);
    }
    assertEquals(LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE + 2, dial.dials.get());
  }

  @Test
  void fetchUnbudgetedBypassesTheSpentBudgetAndDialsAgain() {
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      budget.fetch(100L, EB_A, CERT_1);
    }
    int afterBudget = dial.dials.get();
    dial.succeedFrom = afterBudget + 1;

    assertTrue(
        budget.fetchUnbudgeted(100L, EB_A, CERT_1),
        "the stall path must dial through the delegate, not read the cached miss");
    assertEquals(afterBudget + 1, dial.dials.get());
  }

  @Test
  void fetchUnbudgetedDoesNotLetTheSecondSinkStartANewBudgetedCampaign() {
    CountingDial dial = new CountingDial();
    LeiosSharedClosureBudget budget = new LeiosSharedClosureBudget(dial);

    for (int attempt = 0; attempt < LeiosSharedClosureBudget.ROUNDS_PER_CLOSURE; attempt++) {
      budget.fetch(100L, EB_A, CERT_1);
    }
    int afterBudget = dial.dials.get();

    // The stalling sink dials outside the budget — that is the whole point of the seam.
    budget.fetchUnbudgeted(100L, EB_A, CERT_1);
    int afterStall = dial.dials.get();
    assertEquals(afterBudget + 1, afterStall, "the stall dial must reach the delegate");

    // ...but it must not REFRESH the budget: the sibling sink still gets the standing verdict,
    // or the stall would silently hand the second fold a brand-new campaign.
    assertFalse(budget.fetch(100L, EB_A, CERT_1), "budgeted fetch still returns the cached verdict");
    assertEquals(afterStall, dial.dials.get(), "and dials nothing further");
  }

  @Test
  void aDialThatBreaksItsNeverThrowContractIsAMissNotAnEscape() {
    // EbFoldingBlockSink handles a miss by continuing body-only; an exception escaping into the
    // fold would wedge chain adoption, which is the failure WP9 exists to remove.
    LeiosSharedClosureBudget budget =
        new LeiosSharedClosureBudget(
            (announceSlot, ebHash) -> {
              throw new IllegalStateException("fetcher bug");
            });
    assertFalse(budget.fetch(100L, EB_A, CERT_1));
  }

  @Test
  void theBudgetOwnsNoClock() {
    // A NAMING AND TYPE convention guard, not a behavioural proof: the behaviour is pinned by the
    // tests above and by the end-to-end regression. An earlier version of this fix expired the
    // shared verdict 60 s after the last round, and because governance and both enactors run
    // BETWEEN the two fold sinks with no time bound, a GC pause or a forward clock correction let
    // σ start a second campaign and re-split the ledger. There is no time-based state here to
    // reintroduce it by accident.
    List<String> timeShaped = new ArrayList<>();
    List<Class<?>> classes = new ArrayList<>();
    classes.add(LeiosSharedClosureBudget.class);
    classes.addAll(List.of(LeiosSharedClosureBudget.class.getDeclaredClasses()));
    for (Class<?> c : classes) {
      for (Field f : c.getDeclaredFields()) {
        String name = f.getName().toLowerCase(Locale.ROOT);
        if (name.contains("millis")
            || name.contains("nanos")
            || name.contains("time")
            || name.contains("clock")
            || name.contains("deadline")
            || name.contains("expiry")
            || name.contains("ttl")) {
          timeShaped.add(c.getSimpleName() + "." + f.getName());
        }
        if (java.time.Clock.class.isAssignableFrom(f.getType())
            || java.time.Instant.class.isAssignableFrom(f.getType())) {
          timeShaped.add(c.getSimpleName() + "." + f.getName() + " : " + f.getType().getName());
        }
      }
    }
    assertTrue(
        timeShaped.isEmpty(),
        "the shared budget must be coordinated by explicit signals, not by a clock: " + timeShaped);
  }
}
