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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.HexFormat;

/**
 * <b>One targeted-fetch budget per certified EB, shared by both fold sinks.</b>
 *
 * <p>The UTxO fold and the σ/CertState fold are two separate {@code EbFoldingBlockSink} instances
 * over the same blocks, and each one runs its own {@code obtainClosure} loop. So a certified EB's
 * {@link EbFoldingBlockSink#CLOSURE_FETCH_ATTEMPTS}-round budget was spent TWICE, and — because the
 * two campaigns run at different moments against the same flaky peer — the two halves could reach
 * DIFFERENT verdicts. That is not hypothetical: on the live producer the UTxO sink gave up and
 * folded body-only while the σ sink obtained the same closure moments later, so σ folded
 * transactions the UTxO half never saw and bean's two ledger halves diverged from each other.
 *
 * <p>This decorator makes the budget a property of the CERTIFIED EB rather than of the fold sink:
 * the first sink's rounds decide the EB once, and whichever sink asks after they are spent is
 * served that standing verdict instead of dialling a second campaign.
 *
 * <p><b>What this is NOT: an in-flight memo.</b> {@code CompositeBlockSink.applyBlock} iterates its
 * sinks SEQUENTIALLY on one thread, so by the time σ asks, the UTxO sink's whole obtain loop has
 * already finished. Sharing an in-flight future would therefore never be hit in production. It is
 * the BUDGET and the VERDICT that are shared, which is what makes "one fetch, both sinks" true for
 * sequential callers.
 *
 * <p><b>The first sink keeps its own retries.</b> The budget is the full round count, not one round:
 * a sink's 2nd and 3rd attempts exist so a closure that lands late can still be folded, and
 * suppressing them would trade one bug for a worse one. Sharing removes only the SECOND sink's
 * redundant rounds.
 *
 * <p><b>Scoped to the block, not to a window; no clock at all.</b> The verdict is keyed by the
 * certifying POINT — the identity {@code CompositeBlockSink} hands both sinks — together with the
 * P1 closure identity {@code (announce slot, EB hash)}, and it is discarded on {@link
 * #rollbackTo}. An elapsed-time window cannot express "both sinks have seen this block": they are
 * sequential but NOT adjacent — the governance tracker and both enactors run between them with no
 * bound on how long they take — so a GC pause, an epoch-boundary operation or a forward clock
 * correction would expire the verdict mid-application and let σ start the very second campaign this
 * class exists to prevent. There is deliberately no TTL, no retention window and no sweep: exactly
 * one campaign is retained, because the fold applies one block at a time and the previous block's
 * verdict has no reader left.
 *
 * <p><b>Two EBs at one announce slot never share.</b> A slot battle, an equivocating announcer or
 * two announcing RBs on competing branches all put two distinct EBs at the same announce slot;
 * keying by the slot would hand one EB's verdict, and so one EB's transactions, to the other.
 *
 * <p><b>No concurrency is introduced.</b> The dial itself still happens inline on the caller's
 * thread, to the one delegate this wraps — no fan-out, no extra thread, no cancellation. The lock
 * below is plain mutual exclusion over a counter that two sink instances share; it exists so the
 * shared count is not a data race, not to run anything in parallel.
 */
public final class LeiosSharedClosureBudget implements EbFoldingBlockSink.ClosureFetcher {

  private static final System.Logger LOG =
      System.getLogger(LeiosSharedClosureBudget.class.getName());

  /** Real fetch rounds one certified EB is entitled to, across BOTH fold sinks. */
  public static final int ROUNDS_PER_CLOSURE = EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS;

  /**
   * The identity of one certified EB's fetch campaign: the certifying block that is asking, plus
   * the exact EB it certifies. The point scopes the campaign to ONE composite application; the
   * (announce slot, EB hash) pair is the P1 closure identity, and the announce slot alone is not
   * one.
   */
  private record Scope(long certifySlot, String certifyHashHex, long announceSlot, String ebHex) {}

  /** The one budget that decides a certified EB for both fold sinks. */
  private static final class Budget {
    private int roundsUsed;
    private boolean obtained;
    /** A fold sink gave this EB up body-only; every other sink must do the same. */
    private boolean conceded;
  }

  private final EbFoldingBlockSink.ClosureFetcher dial;
  private final int roundsPerClosure;

  private final Object lock = new Object();
  private Scope scope; // guarded by lock
  private Budget budget; // guarded by lock

  public LeiosSharedClosureBudget(EbFoldingBlockSink.ClosureFetcher dial) {
    this(dial, ROUNDS_PER_CLOSURE);
  }

  LeiosSharedClosureBudget(EbFoldingBlockSink.ClosureFetcher dial, int roundsPerClosure) {
    this.dial = dial == null ? EbFoldingBlockSink.ClosureFetcher.NONE : dial;
    this.roundsPerClosure = Math.max(1, roundsPerClosure);
  }

  /**
   * No certifying point ⇒ no composite application to scope a shared verdict to ⇒ no sharing. The
   * caller gets exactly the wrapped fetcher's behaviour (the boot replay's own resolver, and every
   * pre-existing composition, take this path).
   */
  @Override
  public boolean fetch(long announceSlot, byte[] ebHash) {
    return dial.fetch(announceSlot, ebHash);
  }

  private static Scope scopeOf(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
    return new Scope(
        certifyingPoint.slot(),
        HexFormat.of().formatHex(certifyingPoint.hash()),
        announceSlot,
        HexFormat.of().formatHex(ebHash));
  }

  @Override
  public boolean fetch(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
    if (certifyingPoint == null || ebHash == null) {
      return dial.fetch(announceSlot, ebHash);
    }
    Scope wanted = scopeOf(announceSlot, ebHash, certifyingPoint);
    Budget current;
    synchronized (lock) {
      if (!wanted.equals(scope)) {
        // A different certified EB, or a different block asking about it: a new opportunity, and a
        // fresh budget. Exactly one campaign is retained — no expiry is needed to release it.
        scope = wanted;
        budget = new Budget();
      }
      current = budget;
      if (current.roundsUsed >= roundsPerClosure) {
        // The budget decided this EB. Both fold sinks read the one answer, so they cannot fold
        // different things for the same certified EB.
        return current.obtained;
      }
      current.roundsUsed++;
    }
    // The dial runs OUTSIDE the lock: it is a network round, and holding a shared monitor across it
    // would make one sink's fetch block the other's rollback bookkeeping.
    boolean obtained = false;
    try {
      obtained = dial.fetch(announceSlot, ebHash);
    } catch (RuntimeException fetcherBug) {
      // The fetcher contract is never-throw; a violation is a miss, and must not escape into the
      // fold (EbFoldingBlockSink handles a miss by continuing body-only, never by wedging).
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ Leios closure fetch threw (treating as a miss): " + fetcherBug);
    } finally {
      synchronized (lock) {
        // Only while this is still the campaign we claimed a round from — a rollback in between
        // discarded it, and a verdict from the old chain must not be written into the new one.
        if (current == budget) {
          current.obtained = obtained;
        }
      }
    }
    return obtained;
  }

  /**
   * Stall-before-concede dials: bypass the shared budget so the hold can keep sweeping sources
   * after the ordinary {@link #fetch(long, byte[], LedgerPoint)} rounds are spent. Does not mutate
   * the budget verdict — the σ fold reads the closure from the store once the UTxO stall lands it.
   */
  @Override
  public boolean fetchUnbudgeted(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
    if (certifyingPoint == null || ebHash == null) {
      return dial.fetchUnbudgeted(announceSlot, ebHash, certifyingPoint);
    }
    try {
      return dial.fetch(announceSlot, ebHash);
    } catch (RuntimeException fetcherBug) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ Leios closure unbudgeted fetch threw (treating as a miss): " + fetcherBug);
      return false;
    }
  }

  /**
   * <b>The FOLD decision, shared the same way the fetch budget is.</b>
   *
   * <p>The budget already stops the second sink dialling a second campaign, but it cannot stop it
   * finding the closure: both sinks read the EB store directly, and the repair sweep and the EB
   * follower deposit into that store on their own threads. So the UTxO half can concede while the
   * closure lands moments later and the σ half folds it — the two halves then disagree about one
   * certified EB, which is precisely the divergence this class exists to prevent, reached from the
   * side the fetch verdict does not cover.
   *
   * <p>Scoped and discarded exactly like the fetch verdict: keyed by the certifying point plus the
   * P1 closure identity, dropped on {@link #rollbackTo}. A concession recorded on a branch that no
   * longer exists must not bind a fold on the branch that replaced it.
   */
  @Override
  public void concedeBodyOnly(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
    if (certifyingPoint == null || ebHash == null) {
      return; // unscoped: no composite application to bind a sibling to
    }
    Scope wanted = scopeOf(announceSlot, ebHash, certifyingPoint);
    synchronized (lock) {
      if (!wanted.equals(scope)) {
        // The concession creates the campaign if the fold never had to dial for it.
        scope = wanted;
        budget = new Budget();
      }
      budget.conceded = true;
    }
  }

  @Override
  public boolean concededBodyOnly(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
    if (certifyingPoint == null || ebHash == null) {
      return false;
    }
    Scope wanted = scopeOf(announceSlot, ebHash, certifyingPoint);
    synchronized (lock) {
      return wanted.equals(scope) && budget != null && budget.conceded;
    }
  }

  /**
   * The applied chain rolled back: discard the shared verdict. A CertRB re-presented after a
   * rollback is a genuinely new opportunity — the branch changed, and so may the peers holding the
   * closure — so it must dial again rather than inherit an "unobtainable" computed on a chain that
   * no longer exists.
   */
  @Override
  public void rollbackTo(long slot) {
    synchronized (lock) {
      scope = null;
      budget = null;
    }
  }
}
