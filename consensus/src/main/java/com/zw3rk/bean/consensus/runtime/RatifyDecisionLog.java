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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * WS39: what the LIVE σ and governance trackers were told at each block beyond the block itself, so
 * the settled checkpointer's own pair reaches the SAME state at the same settled point.
 *
 * <p>The settled pair folds the immutable chain k blocks behind the live pair, but the chain is not
 * all it needs. RATIFY/ENACT reach the live pair from outside the fold: the deposit-return answers
 * σ asks for while it crosses a boundary, the proposal prune, the committee hot-key prune (WS48),
 * the enacted major, the reward parameters an enactment stages, and the major the governance
 * tracker hands σ's DRep index. The governance fold also reads {@code govActionLifetime} from the
 * served pparams, which an enactment can change before the settled pair folds the same block. The
 * settled pair used to get none of them (WS37 H1, WS38 H2). Re-deciding them from the settled fold
 * would be a second RATIFY that must agree with the first; this log instead replays the live
 * decisions verbatim.
 *
 * <p><b>Keying.</b> Every effect belongs to the block whose composite application triggered it
 * ({@link #bracket} opens and closes each block) and to a phase: before or after that tracker's own
 * fold of the block, read from the tracker's position. The composite runs the one-shot enactor
 * between the governance fold and the σ fold, so the same call can be "after" for one tracker and
 * "before" for the other. σ's deposit-return answers, and the enacted parameter updates σ applies
 * at a boundary (WS58), are keyed by block and entered epoch.
 *
 * <p><b>Fail closed.</b> {@link #foldSettled} folds a settled block only after the live composite
 * has finished it; before that it answers {@code false} and the checkpointer writes nothing past
 * it. A live rollback drops the decisions above its target. The log is TAINTED — no settled block
 * is folded again this run, so no further checkpoint is written — when it cannot vouch for parity:
 * an effect outside a block, an effect whose phase cannot be placed, an aborted application that
 * carried a state effect, a rollback below what the settled pair consumed, an answer the settled
 * fold asks for that the live fold never gave, or more than {@link #MAX_PENDING} blocks waiting to
 * be consumed. A missing checkpoint costs a refold; a wrong one is resumed from.
 *
 * <p>Thread-safe. The live side runs on the follow thread inside the trackers' monitors; the
 * settled side on the checkpointer thread. The log never calls a tracker while it holds its own
 * monitor.
 */
public final class RatifyDecisionLog {

  private static final System.Logger LOG = System.getLogger(RatifyDecisionLog.class.getName());

  /** Blocks with decisions that may wait for the settled consumer before the log gives up. */
  public static final int MAX_PENDING = 1024;

  /** One recorded non-fold call, replayed on the settled tracker of the same kind. */
  private sealed interface Effect {}

  private record StageRewardParams(long epochInForce, byte[] pparams) implements Effect {}

  private record DRepMajor(int major, Set<Credential> registeredDReps) implements Effect {}

  private record Prune(LedgerPoint point, List<GovActionId> enacted, List<GovActionId> expired)
      implements Effect {}

  private record GovMajor(int major) implements Effect {}

  /** WS48: the committee hot keys pruned to {@code members} at the boundary {@code point}. */
  private record CommitteePrune(LedgerPoint point, Set<Credential> members) implements Effect {}

  /** #6379: the stake-pool votes of {@code poolIds} pruned at the boundary {@code point}. */
  private record RetiredPoolVotePrune(LedgerPoint point, List<byte[]> poolIds) implements Effect {}

  /** Governance was told to count a dormant epoch ({@link GovernanceTracker#countDormantEpoch}). */
  private record DormantEpoch() implements Effect {}

  /** Everything the live pair was told while one block was applied. */
  private static final class Decisions {
    final LedgerPoint block;
    final List<Effect> sigmaBefore = new ArrayList<>();
    final List<Effect> sigmaAfter = new ArrayList<>();
    final List<Effect> govBefore = new ArrayList<>();
    final List<Effect> govAfter = new ArrayList<>();
    final Map<Long, List<GovActionId>> enacted = new HashMap<>();
    final Map<Long, List<GovActionId>> removed = new HashMap<>();

    /** WS58: the parameter updates σ applied entering each epoch at this block. */
    final Map<Long, List<byte[]>> parameterUpdates = new HashMap<>();

    /** WS58: the treasury withdrawals σ applied entering each epoch at this block. */
    final Map<Long, Map<Credential, Long>> withdrawals = new HashMap<>();

    /**
     * WS95: the digest of the certified Endorser Block closure each live tracker folded at this
     * block ({@link #closureDigest}); null when it folded none.
     */
    byte[] sigmaClosure;

    byte[] govClosure;

    /** WS95: the {@code govActionLifetime} the live governance read for that closure. */
    Long closureLifetime;

    /** The {@code dRepActivity} the live governance read for that closure. */
    Long closureDRepActivity;

    Decisions(LedgerPoint block) {
      this.block = block;
    }
  }

  private final TreeMap<Long, Decisions> bySlot = new TreeMap<>();

  /**
   * The {@code govActionLifetime} the live governance fold read, keyed by the slot of the block
   * where it changed: a step function, so the value at a block is the floor entry.
   */
  private final TreeMap<Long, Long> lifetimeBySlot = new TreeMap<>();

  /**
   * The {@code dRepActivity} the live governance fold read, kept like {@link #lifetimeBySlot}: the
   * settled fold sets a DRep's expiry from the same value at the same block.
   */
  private final TreeMap<Long, Long> dRepActivityBySlot = new TreeMap<>();

  /** The block the live composite is applying, or null between blocks. */
  private LedgerPoint open;

  /** Whether {@link #open}'s record was created by this application (not a re-delivery). */
  private boolean openCreated;

  /** Whether this application recorded a state effect (not only answers). */
  private boolean openChangedState;

  /** The newest block the live composite finished, on its current chain. */
  private LedgerPoint finished;

  /** The newest block the settled pair consumed. */
  private long consumedSlot = Long.MIN_VALUE;

  /** Non-null once the log can no longer vouch for parity. */
  private String taint;

  /** The record the settled σ is folding; read by its answer suppliers on the same thread. */
  private volatile Decisions settledFolding;

  /**
   * WS95: true while the settled governance folds a block's closure, before the block's epoch tick;
   * {@link #settledLifetime} then answers what the live fold read for that closure.
   */
  private volatile boolean settledBeforeTick;

  // ---- live side: the trackers ------------------------------------------------------------------
  // Every entry point runs guarded: what the log cannot record taints it (the settled checkpointer
  // stops writing), and nothing is thrown into the live fold that called it.

  /** σ was told to stage enacted reward parameters while at {@code sigmaAt}. */
  synchronized void sigmaStageRewardParams(LedgerPoint sigmaAt, long epochInForce, byte[] pparams) {
    guarded(
        () -> {
          List<Effect> into = placeFor(sigmaAt, true);
          if (into != null) {
            into.add(new StageRewardParams(epochInForce, pparams == null ? null : pparams.clone()));
          }
        });
  }

  /** σ's DRep index was told the enacted major while at {@code sigmaAt}. */
  synchronized void sigmaDRepMajor(LedgerPoint sigmaAt, int major, Set<Credential> registered) {
    guarded(
        () -> {
          List<Effect> into = placeFor(sigmaAt, true);
          if (into != null) {
            into.add(new DRepMajor(major, registered == null ? Set.of() : Set.copyOf(registered)));
          }
        });
  }

  /** σ, folding {@code folding}, was answered these deposit returns for entering {@code epoch}. */
  synchronized void sigmaDepositReturns(
      LedgerPoint folding,
      long epoch,
      Collection<GovActionId> enactedIds,
      Collection<GovActionId> removedIds) {
    guarded(
        () -> {
          if (open == null || folding == null || !folding.equals(open)) {
            taint(
                "σ asked for deposit returns at "
                    + folding
                    + " outside the block in flight "
                    + open);
            return;
          }
          Decisions d = current();
          if (d == null) {
            return;
          }
          d.enacted.put(epoch, List.copyOf(enactedIds == null ? List.of() : enactedIds));
          d.removed.put(epoch, List.copyOf(removedIds == null ? List.of() : removedIds));
        });
  }

  /**
   * WS58: σ, folding {@code folding}, was answered these enacted parameter updates for entering
   * {@code epoch}.
   */
  synchronized void sigmaParameterUpdates(LedgerPoint folding, long epoch, List<byte[]> updates) {
    guarded(
        () -> {
          if (open == null || folding == null || !folding.equals(open)) {
            taint(
                "σ asked for enacted parameter updates at "
                    + folding
                    + " outside the block in flight "
                    + open);
            return;
          }
          Decisions d = current();
          if (d == null) {
            return;
          }
          List<byte[]> copy = new ArrayList<>();
          for (byte[] u : updates == null ? List.<byte[]>of() : updates) {
            copy.add(u.clone());
          }
          d.parameterUpdates.put(epoch, List.copyOf(copy));
        });
  }

  /**
   * WS58: σ, folding {@code folding}, was answered these enacted treasury withdrawals for entering
   * {@code epoch}.
   */
  synchronized void sigmaTreasuryWithdrawals(
      LedgerPoint folding, long epoch, Map<Credential, Long> withdrawals) {
    guarded(
        () -> {
          if (open == null || folding == null || !folding.equals(open)) {
            taint(
                "σ asked for enacted treasury withdrawals at "
                    + folding
                    + " outside the block in flight "
                    + open);
            return;
          }
          Decisions d = current();
          if (d == null) {
            return;
          }
          d.withdrawals.put(
              epoch,
              java.util.Collections.unmodifiableMap(
                  new java.util.LinkedHashMap<>(withdrawals == null ? Map.of() : withdrawals)));
        });
  }

  /** Governance, at {@code govAt}, was told to prune what the boundary at {@code point} removed. */
  synchronized void govPrune(
      LedgerPoint govAt,
      LedgerPoint point,
      Collection<GovActionId> enacted,
      Collection<GovActionId> expired) {
    guarded(
        () -> {
          List<Effect> into = placeFor(govAt, false);
          if (into != null) {
            into.add(
                new Prune(
                    point,
                    List.copyOf(enacted == null ? List.of() : enacted),
                    List.copyOf(expired == null ? List.of() : expired)));
          }
        });
  }

  /**
   * WS48: governance, at {@code govAt}, was told to prune the committee hot keys to the members of
   * the committee the boundary at {@code point} put in force.
   */
  synchronized void govCommitteePrune(
      LedgerPoint govAt, LedgerPoint point, Collection<Credential> members) {
    guarded(
        () -> {
          List<Effect> into = placeFor(govAt, false);
          if (into != null) {
            into.add(new CommitteePrune(point, Set.copyOf(members == null ? Set.of() : members)));
          }
        });
  }

  /**
   * #6379: governance, at {@code govAt}, was told to drop the stake-pool votes of {@code poolIds}
   * at the boundary {@code point} (the pools Dijkstra POOLREAP retired there).
   */
  synchronized void govRetiredPoolPrune(
      LedgerPoint govAt, LedgerPoint point, Collection<byte[]> poolIds) {
    guarded(
        () -> {
          List<Effect> into = placeFor(govAt, false);
          if (into != null) {
            List<byte[]> copy = new ArrayList<>();
            for (byte[] id : poolIds == null ? List.<byte[]>of() : poolIds) {
              if (id != null) {
                copy.add(id.clone());
              }
            }
            into.add(new RetiredPoolVotePrune(point, List.copyOf(copy)));
          }
        });
  }

  /**
   * Governance, folding {@code folding}, read {@code lifetime} from the served pparams. Kept only
   * where it changes.
   */
  synchronized void govLifetime(LedgerPoint folding, long lifetime) {
    guarded(
        () -> {
          if (open == null || !folding.equals(open)) {
            taint("governance folded " + folding + " outside the block in flight " + open);
            return;
          }
          if (folding.slot() <= consumedSlot) {
            taint("governance folded " + folding + ", which the settled pair already consumed");
            return;
          }
          Map.Entry<Long, Long> in = lifetimeBySlot.floorEntry(folding.slot());
          if (in == null || in.getValue() != lifetime) {
            lifetimeBySlot.put(folding.slot(), lifetime);
          }
        });
  }

  /**
   * Governance, folding {@code folding}, read {@code dRepActivity} (the parameter a DRep's expiry
   * is set from). Kept only where it changes, like the lifetime.
   */
  synchronized void govDRepActivity(LedgerPoint folding, long dRepActivity) {
    guarded(
        () -> {
          if (open == null || !folding.equals(open)) {
            taint("governance folded " + folding + " outside the block in flight " + open);
            return;
          }
          if (folding.slot() <= consumedSlot) {
            taint("governance folded " + folding + ", which the settled pair already consumed");
            return;
          }
          Map.Entry<Long, Long> in = dRepActivityBySlot.floorEntry(folding.slot());
          if (in == null || in.getValue() != dRepActivity) {
            dRepActivityBySlot.put(folding.slot(), dRepActivity);
          }
        });
  }

  /**
   * Governance, at {@code govAt}, was told to count a dormant epoch. It is told at its epoch tick,
   * before the block's own transactions, and the settled governance is told at the same place.
   */
  synchronized void govDormantEpoch(LedgerPoint govAt) {
    guarded(
        () -> {
          List<Effect> into = placeFor(govAt, false);
          if (into != null) {
            into.add(new DormantEpoch());
          }
        });
  }

  /**
   * WS95: σ, folding {@code folding}, folded this certified Endorser Block closure (non-empty). The
   * settled σ must fold the same closure at the same block.
   */
  synchronized void sigmaClosure(LedgerPoint folding, List<byte[]> closure) {
    guarded(
        () -> {
          Decisions d = closureRecord("σ", folding);
          if (d != null) {
            d.sigmaClosure = closureDigest(closure);
          }
        });
  }

  /**
   * WS95: governance, folding {@code folding}, folded this certified Endorser Block closure
   * (non-empty) under {@code lifetime}, the {@code govActionLifetime} in force before the block's
   * epoch tick.
   */
  synchronized void govClosure(LedgerPoint folding, List<byte[]> closure, long lifetime) {
    govClosure(folding, closure, lifetime, -1L);
  }

  /** As above, with the {@code dRepActivity} in force before the block's epoch tick. */
  synchronized void govClosure(
      LedgerPoint folding, List<byte[]> closure, long lifetime, long dRepActivity) {
    guarded(
        () -> {
          Decisions d = closureRecord("governance", folding);
          if (d != null) {
            d.govClosure = closureDigest(closure);
            d.closureLifetime = lifetime;
            d.closureDRepActivity = dRepActivity;
          }
        });
  }

  /** The record of the block in flight for a closure {@code who} folds at {@code folding}. */
  private Decisions closureRecord(String who, LedgerPoint folding) {
    if (open == null || folding == null || !folding.equals(open)) {
      taint(who + " folded a closure at " + folding + " outside the block in flight " + open);
      return null;
    }
    return current();
  }

  /**
   * WS95: a digest of a closure's entries, in order. The settled pair compares it instead of
   * holding up to {@link #MAX_PENDING} closures.
   */
  static byte[] closureDigest(List<byte[]> closure) {
    try {
      java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
      byte[] lenBytes = new byte[Integer.BYTES];
      for (byte[] entry : closure) {
        lenBytes[0] = (byte) (entry.length >>> 24);
        lenBytes[1] = (byte) (entry.length >>> 16);
        lenBytes[2] = (byte) (entry.length >>> 8);
        lenBytes[3] = (byte) entry.length;
        md.update(lenBytes);
        md.update(entry);
      }
      return md.digest();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** Governance, at {@code govAt}, was told the enacted major. */
  synchronized void govMajor(LedgerPoint govAt, int major) {
    guarded(
        () -> {
          List<Effect> into = placeFor(govAt, false);
          if (into != null) {
            into.add(new GovMajor(major));
          }
        });
  }

  /** Run one live-side step. A throw taints the log; it never reaches the live caller. */
  private void guarded(Runnable step) {
    if (taint != null) {
      return;
    }
    try {
      step.run();
    } catch (RuntimeException e) {
      taint("a live decision could not be recorded: " + e);
    }
  }

  /**
   * The list an effect of a tracker sitting at {@code trackerAt} belongs in: "after" when that
   * tracker has folded the block in flight, "before" when it has not reached it yet. Anything else
   * cannot be replayed at the same instant, so it taints.
   */
  private List<Effect> placeFor(LedgerPoint trackerAt, boolean sigma) {
    if (taint != null) {
      return null;
    }
    if (open == null) {
      taint("a " + (sigma ? "σ" : "governance") + " decision arrived outside any block");
      return null;
    }
    Decisions d = current();
    if (d == null) {
      return null;
    }
    boolean after = trackerAt != null && trackerAt.equals(open);
    boolean before = trackerAt == null || trackerAt.slot() < open.slot();
    if (!after && !before) {
      taint(
          "a "
              + (sigma ? "σ" : "governance")
              + " decision arrived at "
              + trackerAt
              + " while block "
              + open
              + " was applied");
      return null;
    }
    openChangedState = true;
    return sigma ? (after ? d.sigmaAfter : d.sigmaBefore) : (after ? d.govAfter : d.govBefore);
  }

  /** The record of the block in flight, created on first use. */
  private Decisions current() {
    if (open.slot() <= consumedSlot) {
      taint("a decision arrived at " + open + ", which the settled pair already consumed");
      return null;
    }
    Decisions d = bySlot.get(open.slot());
    if (d != null && !d.block.equals(open)) {
      taint("two blocks at slot " + open.slot() + ": " + d.block + " and " + open);
      return null;
    }
    if (d == null) {
      if (bySlot.size() >= MAX_PENDING) {
        taint(MAX_PENDING + " blocks of decisions wait for the settled consumer");
        return null;
      }
      d = new Decisions(open);
      bySlot.put(open.slot(), d);
      openCreated = true;
    }
    return d;
  }

  // ---- live side: the composite -----------------------------------------------------------------

  /**
   * Wrap the live composite so the log knows which block each decision belongs to and when that
   * block is finished. Every application and rollback of the live pair must go through it.
   */
  public BlockSink bracket(BlockSink composite) {
    return new Bracket(composite);
  }

  private synchronized void begin(LedgerPoint point) {
    if (open != null) {
      taint("block " + point + " applied while " + open + " is still in flight");
    }
    open = point;
    openCreated = false;
    openChangedState = false;
  }

  private synchronized void end(LedgerPoint point) {
    if (finished == null || point.slot() >= finished.slot()) {
      finished = point;
    }
    open = null;
  }

  private synchronized void abort(LedgerPoint point) {
    if (openChangedState) {
      // The composite rolled the block back, but a decision may have outlived it on a live
      // tracker (a σ effect journaled on the parent's frame). The settled pair cannot follow that.
      taint("the application of " + point + " failed after the live pair was told a decision");
    } else if (openCreated) {
      bySlot.remove(point.slot());
    }
    open = null;
  }

  private synchronized void rolledBackTo(LedgerPoint point) {
    if (point == null) {
      return;
    }
    if (point.slot() < consumedSlot) {
      taint("the live pair rolled back to " + point + ", below the settled consumer");
    }
    bySlot.tailMap(point.slot(), false).clear();
    lifetimeBySlot.tailMap(point.slot(), false).clear();
    dRepActivityBySlot.tailMap(point.slot(), false).clear();
    if (finished != null && finished.slot() > point.slot()) {
      finished = point;
    }
  }

  private void taint(String why) {
    if (taint == null) {
      taint = why;
      bySlot.clear();
      lifetimeBySlot.clear();
      dRepActivityBySlot.clear();
      LOG.log(
          System.Logger.Level.WARNING,
          "[ledger-checkpoint] WS39 settled decisions unavailable for the rest of this run ("
              + why
              + "); no further LedgerCheckpoint is written, the next boot refolds");
    }
  }

  /** Why the log stopped vouching for parity, or empty while it still does. */
  public synchronized Optional<String> taint() {
    return Optional.ofNullable(taint);
  }

  // ---- settled side
  // ------------------------------------------------------------------------------

  /**
   * Serve the settled σ's deposit-return questions, and (WS58) its enacted parameter updates and
   * treasury withdrawals, from the live answers. A question the live fold never answered at that
   * block throws and taints; the log never invents an answer.
   */
  public void answerSettled(LedgerStateTracker settledSigma) {
    settledSigma.setEnactedIdsForEpoch(epoch -> answer(true, epoch));
    settledSigma.setRemovedDueToEnactmentForEpoch(epoch -> answer(false, epoch));
    settledSigma.setEnactedParameterUpdatesForEpoch(this::answerParameterUpdates);
    settledSigma.setEnactedTreasuryWithdrawalsForEpoch(this::answerWithdrawals);
  }

  /**
   * Serve the settled governance's {@code govActionLifetime} from what the live fold read at the
   * same block. A block the live fold never read it for throws and taints.
   */
  public void answerSettled(GovernanceTracker settledGov) {
    settledGov.setGovActionLifetime(this::settledLifetime);
    settledGov.setDRepActivity(this::settledDRepActivity);
  }

  /**
   * The {@code dRepActivity} the live governance read at the block the settled governance is
   * folding. A block the live fold never read it for throws and taints, as for the lifetime.
   */
  private long settledDRepActivity() {
    Decisions d = settledFolding;
    if (settledBeforeTick && d != null && d.closureDRepActivity != null) {
      return d.closureDRepActivity;
    }
    synchronized (this) {
      Map.Entry<Long, Long> at = d == null ? null : dRepActivityBySlot.floorEntry(d.block.slot());
      if (at == null) {
        taint("the settled governance fold read dRepActivity where the live fold never did");
        throw new IllegalStateException(
            "no live dRepActivity" + (d == null ? "" : " at " + d.block));
      }
      return at.getValue();
    }
  }

  private long settledLifetime() {
    Decisions d = settledFolding;
    if (settledBeforeTick && d != null && d.closureLifetime != null) {
      return d.closureLifetime;
    }
    synchronized (this) {
      Map.Entry<Long, Long> at = d == null ? null : lifetimeBySlot.floorEntry(d.block.slot());
      if (at == null) {
        taint("the settled governance fold read govActionLifetime where the live fold never did");
        throw new IllegalStateException(
            "WS39: no live govActionLifetime" + (d == null ? "" : " at " + d.block));
      }
      return at.getValue();
    }
  }

  private List<GovActionId> answer(boolean enacted, long epoch) {
    Decisions d = settledFolding;
    List<GovActionId> ids = d == null ? null : (enacted ? d.enacted : d.removed).get(epoch);
    if (ids == null) {
      synchronized (this) {
        taint(
            "the settled fold asked for epoch "
                + epoch
                + " deposit returns the live fold never gave");
      }
      throw new IllegalStateException(
          "WS39: no live deposit-return decision for epoch "
              + epoch
              + (d == null ? "" : " at " + d.block));
    }
    return ids;
  }

  /** WS58: the treasury withdrawals the live σ applied entering {@code epoch} at the same block. */
  private Map<Credential, Long> answerWithdrawals(long epoch) {
    Decisions d = settledFolding;
    Map<Credential, Long> w = d == null ? null : d.withdrawals.get(epoch);
    if (w == null) {
      synchronized (this) {
        taint(
            "the settled fold asked for epoch "
                + epoch
                + " treasury withdrawals the live fold never gave");
      }
      throw new IllegalStateException(
          "WS58: no live treasury-withdrawal decision for epoch "
              + epoch
              + (d == null ? "" : " at " + d.block));
    }
    return w;
  }

  /** WS58: the parameter updates the live σ applied entering {@code epoch} at the same block. */
  private List<byte[]> answerParameterUpdates(long epoch) {
    Decisions d = settledFolding;
    List<byte[]> updates = d == null ? null : d.parameterUpdates.get(epoch);
    if (updates == null) {
      synchronized (this) {
        taint(
            "the settled fold asked for epoch "
                + epoch
                + " parameter updates the live fold never gave");
      }
      throw new IllegalStateException(
          "WS58: no live parameter-update decision for epoch "
              + epoch
              + (d == null ? "" : " at " + d.block));
    }
    return updates;
  }

  /**
   * WS95: whether {@link #foldSettled} may fold {@code point} now: the log vouches for parity and
   * the live composite has finished that block. A caller that resolves a block's closure before it
   * folds asks first, so a block that must wait leaves nothing resolved behind.
   */
  public synchronized boolean settledReady(LedgerPoint point) {
    return taint == null && finished != null && finished.slot() >= point.slot();
  }

  /**
   * Fold one settled block into the settled pair, together with every decision the live pair got at
   * that block, in the live order. Returns {@code false}, and folds nothing, while the live
   * composite has not finished this block or once the log is tainted.
   */
  public boolean foldSettled(
      LedgerPoint point, byte[] rawBlock, LedgerStateTracker sigma, GovernanceTracker gov) {
    return foldSettled(point, rawBlock, null, sigma, gov);
  }

  /**
   * As above, with the certified Endorser Block closure the block certifies ({@code null}: none, an
   * RB-only fold). WS95: the live pair folds that closure onto the parent's unticked state, then
   * ticks, then folds the block's own transactions (ouroboros-consensus {@code 27fa649} {@code
   * Storage/LedgerDB/Forker.hs:651-662}; the replay of a stored block resolves and applies it the
   * same way, {@code :574-594}). The settled pair folds the same closure in the same place. It must
   * be the closure the live pair folded: a different one (a closure the live fold conceded
   * body-only and the store holds now, or the reverse) taints the log, and nothing is folded.
   */
  public boolean foldSettled(
      LedgerPoint point,
      byte[] rawBlock,
      List<byte[]> certifiedClosure,
      LedgerStateTracker sigma,
      GovernanceTracker gov) {
    List<byte[]> closure = certifiedClosure == null ? List.of() : certifiedClosure;
    byte[] settledClosure = closure.isEmpty() ? null : closureDigest(closure);
    Decisions d;
    synchronized (this) {
      if (taint != null || finished == null || finished.slot() < point.slot()) {
        return false;
      }
      d = bySlot.get(point.slot());
      if (d != null && !d.block.equals(point)) {
        taint("the settled block " + point + " is not the live block " + d.block);
        return false;
      }
      if (d == null) {
        d = new Decisions(point); // the live pair was told nothing beyond this block
      }
      if (!java.util.Arrays.equals(settledClosure, d.sigmaClosure)
          || !java.util.Arrays.equals(settledClosure, d.govClosure)) {
        taint("the settled block " + point + " carries another closure than the live pair folded");
        return false;
      }
    }
    Decisions folding = d;
    settledFolding = folding;
    try {
      replay(folding.sigmaBefore, sigma, gov);
      if (certifiedClosure == null) {
        sigma.applyBlock(point, rawBlock);
      } else {
        sigma.applyCertifiedBlock(point, rawBlock, certifiedClosure);
      }
      replay(folding.sigmaAfter, sigma, gov);
      // Governance's "before" decisions arrive while it still sits at the parent, i.e. at its
      // epoch tick, which follows the closure (GovernanceTracker#foldAtTick).
      settledBeforeTick = true;
      gov.foldAtTick(
          () -> {
            settledBeforeTick = false;
            replay(folding.govBefore, sigma, gov);
          },
          () -> gov.applyBlock(point, rawBlock, closure));
      replay(folding.govAfter, sigma, gov);
    } finally {
      settledBeforeTick = false;
      settledFolding = null;
    }
    synchronized (this) {
      consumedSlot = Math.max(consumedSlot, point.slot());
      bySlot.headMap(point.slot(), true).clear();
      Long lifetimeFrom = lifetimeBySlot.floorKey(point.slot());
      if (lifetimeFrom != null) {
        lifetimeBySlot.headMap(lifetimeFrom, false).clear(); // the floor still serves what follows
      }
      Long activityFrom = dRepActivityBySlot.floorKey(point.slot());
      if (activityFrom != null) {
        dRepActivityBySlot.headMap(activityFrom, false).clear();
      }
      return taint == null;
    }
  }

  private static void replay(
      List<Effect> effects, LedgerStateTracker sigma, GovernanceTracker gov) {
    for (Effect e : effects) {
      switch (e) {
        case StageRewardParams s -> sigma.stageEnactedRewardParams(s.epochInForce(), s.pparams());
        case DRepMajor m -> sigma.setDRepDelegationProtocolMajor(m.major(), m.registeredDReps());
        case Prune p -> gov.pruneRatified(p.point(), p.enacted(), p.expired());
        case GovMajor m -> gov.setProtocolMajor(m.major());
        case CommitteePrune c -> gov.pruneCommitteeHotKeys(c.point(), c.members());
        case RetiredPoolVotePrune r -> gov.dropRetiredStakePoolVotes(r.point(), r.poolIds());
        case DormantEpoch d -> gov.countDormantEpoch();
      }
    }
  }

  /** The bracket's own bookkeeping, guarded like the tracker entry points. */
  private synchronized void bookkeeping(Runnable step) {
    try {
      step.run();
    } catch (RuntimeException e) {
      taint("the live block bookkeeping failed: " + e);
    }
  }

  /** The decorator {@link #bracket} returns. */
  private final class Bracket implements BlockSink {
    private final BlockSink delegate;

    Bracket(BlockSink delegate) {
      this.delegate = delegate;
    }

    private void around(LedgerPoint point, Runnable apply) {
      bookkeeping(() -> begin(point));
      try {
        apply.run();
      } catch (RuntimeException | Error e) {
        bookkeeping(() -> abort(point));
        throw e;
      }
      bookkeeping(() -> end(point));
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      around(point, () -> delegate.applyBlock(point, rawBlock));
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      around(point, () -> delegate.applyBlock(point, rawBlock, endorserBlockTxBodies));
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      around(point, () -> delegate.applyCertifiedBlock(point, rawBlock, certifiedClosure));
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      around(pre.point(), () -> delegate.applyDecoded(pre));
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      try {
        delegate.rollbackTo(point);
      } finally {
        bookkeeping(() -> rolledBackTo(point));
      }
    }

    @Override
    public AdoptionScope adoptionScope() {
      return delegate.adoptionScope();
    }

    @Override
    public void beginReorgBatch() {
      delegate.beginReorgBatch();
    }

    @Override
    public void endReorgBatch() {
      delegate.endReorgBatch();
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delegate.appliedPoint();
    }

    @Override
    public boolean realignTo(LedgerPoint resumePoint) {
      return delegate.realignTo(resumePoint);
    }
  }
}
