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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>pre-Conway</b> protocol-parameter update (PPUP/UPEC) tally state: the accumulated
 * genesis-key proposals and the genesis-quorum voting that turns them into an applied parameter
 * change at each epoch boundary. This is the state the Shelley→Babbage {@code update} field
 * (tx-body key 6, decoded by {@link UpdateProposals}) feeds; Conway retired it in favour of
 * on-chain {@code ParameterChange} governance actions.
 *
 * <p><b>Pure and immutable</b> — every mutator returns a fresh instance and never touches {@code
 * this}, so a journaling layer (task T5.4-F) can snapshot and roll it back by simply retaining the
 * old reference, exactly like an enactment snapshot. Two states are {@link #equals equal} iff their
 * config <em>and</em> their two proposal maps are equal; {@link ParamsUpdate} equality is
 * byte-exact over the verbatim {@code protocol_param_update} bytes, so map equality is the same
 * whole-value identity the quorum tally uses.
 *
 * <p><b>Byte-exact vs {@code IntersectMBO/cardano-ledger}.</b> The three moving parts mirror:
 *
 * <ul>
 *   <li><b>Collection &amp; epoch routing</b> — {@code Shelley/Rules/Ppup.hs:160-219} ({@code
 *       ppupTransitionNonEmpty}). For a block at {@code slot}, {@code tooLate = firstSlotNextEpoch
 *       *- Duration (2 * stabilityWindow)} (the {@code *-} operator clamps at the origin: {@code s
 *       > d ? s - d : 0}, {@code Slot.hs:54-55}). {@code slot < tooLate} routes the update into the
 *       current-epoch {@link #proposals} (target epoch must be the current one), otherwise into the
 *       next-epoch {@link #futureProposals} (target must be {@code currentEpoch + 1}). Merge is
 *       genesis-key <em>last-write-wins</em> — the union-override-right {@code ⨃} — so a later
 *       proposal from the same genesis key replaces the earlier one.
 *   <li><b>Quorum tally</b> — {@code Shelley/Rules/Upec.hs:118-147} ({@code votedValue}). Invert
 *       {@code proposals :: genKeyHash -> ParamsUpdate} into {@code ParamsUpdate -> count}
 *       (grouping by byte-exact whole-value equality), keep the updates whose vote count is {@code
 *       >=} {@code updateQuorum}. Because the quorum is required to be strictly greater than half
 *       the genesis nodes, at most one update can clear it, so the result is {@code Optional} of a
 *       single winner (empty when none, or — defensively, matching {@code case length consensus of
 *       1 -> Just; _ -> Nothing} — when a mis-set sub-majority quorum admits more than one).
 *   <li><b>Boundary transition</b> — {@code Shelley/Rules/Newpp.hs:116-135} ({@code updatePpup}):
 *       after reading off the winner, clear {@code proposals} and promote {@code futureProposals}
 *       into {@code proposals}, leaving {@code futureProposals} empty.
 * </ul>
 *
 * <p><b>Deviations, and why they are byte-safe here.</b> bean folds <em>accepted</em> blocks, whose
 * txs already passed the full Shelley PPUP rule upstream, so two of that rule's checks are
 * structurally redundant and are intentionally omitted:
 *
 * <ul>
 *   <li>The {@code dom pup ⊆ dom genDelegs} genesis-key membership check and the {@code
 *       pvCanFollow} protocol-version check gate <em>acceptance</em>; by the time a block reaches
 *       this fold both have passed, so the genesis-key hashes keying an accepted {@code update} are
 *       already witness-validated and can be tallied directly (no {@code genDelegs} needed). For
 *       the same reason {@code updatePpup}'s "reset {@code futureProposals} unless all can follow"
 *       branch never fires on accepted history, so the promotion here is unconditional.
 *   <li>{@code stabilityWindow} follows {@code Shelley/StabilityWindow.hs:19-20}, which is {@code
 *       ceiling (3k / f)} — <em>not</em> {@code floor}. For every deployed network {@code 3k/f} is
 *       integral (mainnet {@code k=2160}, {@code f=1/20} ⇒ {@code 129600}) so the two agree, but
 *       the reference is authoritative and this uses {@code ceiling} for byte-exactness on any
 *       non-integral synthetic {@code (k, f)}.
 * </ul>
 *
 * The {@code targetEpoch} mismatch that the reference turns into a {@code PPUpdateWrongEpoch}
 * predicate failure (rejecting the tx) is preserved here as a defensive {@link
 * IllegalArgumentException}: on accepted history it can never fire, so a throw signals a
 * decode/epoch bug rather than a normal outcome.
 */
public final class PreConwayUpdateState {

  /**
   * The stability window {@code ceiling(3k/f)}, in slots — the length of the tail-window cutoff.
   */
  private final long stabilityWindow;

  /** The genesis quorum: an update needs {@code >= updateQuorum} identical votes to be applied. */
  private final long updateQuorum;

  /** Current-epoch proposals, keyed by the lowercase hex of the 28-byte genesis-key hash. */
  private final Map<String, ParamsUpdate> proposals;

  /** Next-epoch (tail-window) proposals, promoted to {@link #proposals} at the boundary. */
  private final Map<String, ParamsUpdate> futureProposals;

  private PreConwayUpdateState(
      long stabilityWindow,
      long updateQuorum,
      Map<String, ParamsUpdate> proposals,
      Map<String, ParamsUpdate> futureProposals) {
    this.stabilityWindow = stabilityWindow;
    this.updateQuorum = updateQuorum;
    // Defensive immutable copies preserving insertion (wire) order.
    this.proposals = Map.copyOf(proposals);
    this.futureProposals = Map.copyOf(futureProposals);
  }

  /**
   * The initial (empty) state for a network with security parameter {@code k}, active-slot
   * coefficient {@code f} and genesis {@code updateQuorum}, all from shelley-genesis. The stability
   * window is derived as {@code ceiling(3k/f)} ({@code Shelley/StabilityWindow.hs}).
   *
   * @param securityParam shelley-genesis {@code securityParam} (k), &gt; 0
   * @param activeSlotCoeff shelley-genesis {@code activeSlotsCoeff} (f) as an exact rational, &gt;
   *     0
   * @param updateQuorum shelley-genesis {@code updateQuorum} (mainnet 5), &gt; 0
   * @throws IllegalArgumentException if {@code updateQuorum} is not positive, the same refusal as
   *     {@link #restore}: {@link #tally} keeps every update with {@code >= updateQuorum} votes, so
   *     a quorum of 0 or less would be met by any single proposal ({@code sgUpdateQuorum} is a
   *     {@code Word64} upstream, and {@code validateGenesis} wants it above half the genesis nodes,
   *     {@code Shelley/Genesis.hs:317, 757-762})
   */
  public static PreConwayUpdateState initial(
      long securityParam, Ratio activeSlotCoeff, long updateQuorum) {
    if (updateQuorum <= 0) {
      throw new IllegalArgumentException("updateQuorum must be positive: " + updateQuorum);
    }
    return new PreConwayUpdateState(
        computeStabilityWindow(securityParam, activeSlotCoeff), updateQuorum, Map.of(), Map.of());
  }

  /**
   * Restore an exact checkpointed state without re-deriving its network parameters or replaying
   * proposals through the epoch-routing rule.
   *
   * <p>The proposal maps are defensively copied by the constructor. This factory deliberately has
   * no defaults: all four state fields must be supplied by the checkpoint decoder.
   */
  public static PreConwayUpdateState restore(
      long stabilityWindow,
      long updateQuorum,
      Map<String, ParamsUpdate> proposals,
      Map<String, ParamsUpdate> futureProposals) {
    if (stabilityWindow <= 0) {
      throw new IllegalArgumentException("stabilityWindow must be positive: " + stabilityWindow);
    }
    if (updateQuorum <= 0) {
      throw new IllegalArgumentException("updateQuorum must be positive: " + updateQuorum);
    }
    Objects.requireNonNull(proposals, "proposals");
    Objects.requireNonNull(futureProposals, "futureProposals");
    return new PreConwayUpdateState(stabilityWindow, updateQuorum, proposals, futureProposals);
  }

  /**
   * {@code ceiling(3k / f)} in slots, mirroring {@code computeStabilityWindow} ({@code
   * Shelley/StabilityWindow.hs:19-20}). With {@code f = num/den} the exact ceiling of {@code 3k·den
   * / num} is computed over {@link BigInteger} so no rounding creeps in for a non-integral ratio.
   */
  public static long computeStabilityWindow(long securityParam, Ratio activeSlotCoeff) {
    if (securityParam <= 0) {
      throw new IllegalArgumentException("securityParam must be positive: " + securityParam);
    }
    if (activeSlotCoeff.numerator().signum() <= 0) {
      throw new IllegalArgumentException("activeSlotCoeff must be positive: " + activeSlotCoeff);
    }
    // 3 * k / f = 3k * den / num, ceiling for positive operands = (a + b - 1) / b.
    BigInteger threeK = BigInteger.valueOf(3L * securityParam);
    BigInteger numerator = threeK.multiply(activeSlotCoeff.denominator());
    BigInteger denominator = activeSlotCoeff.numerator();
    BigInteger[] qr = numerator.divideAndRemainder(denominator);
    long floor = qr[0].longValueExact();
    return qr[1].signum() != 0 ? floor + 1 : floor;
  }

  // ---- collection (Ppup.hs) ------------------------------------------------------------------

  /**
   * Fold one accepted tx's decoded {@code update} into the state, routing by the block slot
   * relative to the {@code 2·stabilityWindow} tail-window cutoff ({@code ppupTransitionNonEmpty}).
   * Returns a new state; {@code this} is unchanged.
   *
   * <p>{@code tooLate = firstSlotNextEpoch - 2·stabilityWindow}, clamped at 0 ({@code *-}). A block
   * at {@code blockSlot < tooLate} is early enough for a current-epoch change, so the update merges
   * into {@link #proposals} and its {@link Update#targetEpoch()} must equal {@code currentEpoch};
   * from {@code tooLate} onward the change can only land next epoch, so it merges into {@link
   * #futureProposals} and its target must be {@code currentEpoch + 1}. Merge is per-genesis-key
   * last-write-wins.
   *
   * @param update the decoded {@code update} field ({@link UpdateProposals#fromTxBody})
   * @param blockSlot the slot of the block carrying this tx
   * @param currentEpoch the epoch of {@code blockSlot}
   * @param firstSlotNextEpoch the first slot of {@code currentEpoch + 1}
   * @throws IllegalArgumentException if the update's target epoch does not match the slot's window
   *     (an accepted-block invariant — see the class doc)
   */
  public PreConwayUpdateState collect(
      Update update, long blockSlot, long currentEpoch, long firstSlotNextEpoch) {
    long twoWindows = 2L * stabilityWindow;
    long tooLate = firstSlotNextEpoch > twoWindows ? firstSlotNextEpoch - twoWindows : 0L;

    if (blockSlot < tooLate) {
      requireTargetEpoch(update, currentEpoch, "current", blockSlot, tooLate);
      return withProposals(mergeLastWriteWins(proposals, update.byGenesisKey()));
    }
    requireTargetEpoch(update, currentEpoch + 1, "next", blockSlot, tooLate);
    return withFutureProposals(mergeLastWriteWins(futureProposals, update.byGenesisKey()));
  }

  private static void requireTargetEpoch(
      Update update, long expected, String window, long blockSlot, long tooLate) {
    if (update.targetEpoch() != expected) {
      throw new IllegalArgumentException(
          "pre-Conway update targets epoch "
              + update.targetEpoch()
              + " but slot "
              + blockSlot
              + " (tooLate="
              + tooLate
              + ") requires the "
              + window
              + "-epoch target "
              + expected);
    }
  }

  /**
   * Union-override-right ({@code ⨃}): a fresh map of {@code base} with {@code incoming} overlaid,
   * so a genesis key present in both takes the {@code incoming} (later) proposal.
   */
  private static Map<String, ParamsUpdate> mergeLastWriteWins(
      Map<String, ParamsUpdate> base, Map<String, ParamsUpdate> incoming) {
    Map<String, ParamsUpdate> merged = new LinkedHashMap<>(base);
    merged.putAll(incoming);
    return merged;
  }

  // ---- tally (Upec.hs votedValue) ------------------------------------------------------------

  /**
   * The genesis-quorum winner among the current-epoch {@link #proposals}, or empty if none clears
   * the quorum ({@code votedValue}). Proposals are grouped by byte-exact whole-value equality
   * ({@link ParamsUpdate#equals}); an update with {@code >= updateQuorum} votes wins. Because a
   * valid quorum exceeds half the genesis nodes at most one update can qualify, so a single winner
   * (or empty) is returned; a sub-majority quorum admitting two or more distinct winners yields
   * empty, matching the reference's {@code case length consensus of 1 -> Just; _ -> Nothing}.
   */
  public Optional<ParamsUpdate> tally() {
    // Invert genKeyHash -> ParamsUpdate into ParamsUpdate -> vote count (byte-exact grouping).
    Map<ParamsUpdate, Integer> votes = new LinkedHashMap<>();
    for (ParamsUpdate vote : proposals.values()) {
      votes.merge(vote, 1, Integer::sum);
    }
    ParamsUpdate winner = null;
    int winners = 0;
    for (Map.Entry<ParamsUpdate, Integer> e : votes.entrySet()) {
      if (e.getValue() >= updateQuorum) {
        winner = e.getKey();
        winners++;
      }
    }
    return winners == 1 ? Optional.of(winner) : Optional.empty();
  }

  // ---- boundary (Newpp.hs updatePpup) --------------------------------------------------------

  /**
   * Apply the epoch boundary: read the quorum {@link #tally() winner} off the current proposals,
   * then clear proposals and promote {@link #futureProposals} into place, emptying the future set
   * ({@code updatePpup}). Returns both the winner (for the parameter-change applier, task T5.4-D)
   * and the new state.
   */
  public BoundaryResult atEpochBoundary() {
    Optional<ParamsUpdate> winner = tally();
    PreConwayUpdateState next =
        new PreConwayUpdateState(stabilityWindow, updateQuorum, futureProposals, Map.of());
    return new BoundaryResult(winner, next);
  }

  /** The outcome of {@link #atEpochBoundary()}: the applied update (if any) and the post-state. */
  public record BoundaryResult(Optional<ParamsUpdate> winner, PreConwayUpdateState next) {
    public BoundaryResult {
      Objects.requireNonNull(winner, "winner");
      Objects.requireNonNull(next, "next");
    }
  }

  // ---- accessors (journaling / inspection) ---------------------------------------------------

  private PreConwayUpdateState withProposals(Map<String, ParamsUpdate> newProposals) {
    return new PreConwayUpdateState(stabilityWindow, updateQuorum, newProposals, futureProposals);
  }

  private PreConwayUpdateState withFutureProposals(Map<String, ParamsUpdate> newFuture) {
    return new PreConwayUpdateState(stabilityWindow, updateQuorum, proposals, newFuture);
  }

  /** The current-epoch proposals, by lowercase-hex genesis-key hash (unmodifiable). */
  public Map<String, ParamsUpdate> proposals() {
    return proposals;
  }

  /** The next-epoch (tail-window) proposals, by lowercase-hex genesis-key hash (unmodifiable). */
  public Map<String, ParamsUpdate> futureProposals() {
    return futureProposals;
  }

  /** The derived stability window {@code ceiling(3k/f)} in slots. */
  public long stabilityWindow() {
    return stabilityWindow;
  }

  /** The genesis quorum threshold. */
  public long updateQuorum() {
    return updateQuorum;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof PreConwayUpdateState other
        && stabilityWindow == other.stabilityWindow
        && updateQuorum == other.updateQuorum
        && proposals.equals(other.proposals)
        && futureProposals.equals(other.futureProposals);
  }

  @Override
  public int hashCode() {
    return Objects.hash(stabilityWindow, updateQuorum, proposals, futureProposals);
  }

  @Override
  public String toString() {
    return "PreConwayUpdateState{stabilityWindow="
        + stabilityWindow
        + ", updateQuorum="
        + updateQuorum
        + ", proposals="
        + proposals.keySet()
        + ", futureProposals="
        + futureProposals.keySet()
        + '}';
  }
}
