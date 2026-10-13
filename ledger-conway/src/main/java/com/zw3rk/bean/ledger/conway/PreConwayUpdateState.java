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
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;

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
 * config, their two proposal maps <em>and</em> their genesis delegations are equal; {@link
 * ParamsUpdate} equality is byte-exact over the verbatim {@code protocol_param_update} bytes, so
 * two states are equal iff they checkpoint to the same bytes. The quorum tally does not count by
 * that identity: it counts by the decoded value of a proposal ({@link ParamsUpdate#values()}).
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
 *   <li><b>Quorum tally</b> — {@code votedFuturePParams} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-227} at {@code a8202cd7f3};
 *       {@code :217-230} at {@code cardano-ledger-conway-1.22.1.0}; {@code votedValue} in older
 *       revisions). Invert {@code proposals :: genKeyHash -> ParamsUpdate} into {@code value ->
 *       count}, grouping by the decoded value of a proposal ({@link ParamsUpdate#values()}: the key
 *       of the upstream {@code Map (PParamsUpdate era) Word64}), and keep the values whose vote
 *       count is {@code >=} {@code updateQuorum}. Because the quorum is required to be strictly
 *       greater than half the genesis nodes, at most one value can clear it, so the result is
 *       {@code Optional} of a single winner (empty when none, or — defensively, matching {@code
 *       [ppu] <- Just $ Map.keys consensus} — when a mis-set sub-majority quorum admits more than
 *       one). Which of the winning votes' bytes stand for the value is fixed by {@link #tally}.
 *   <li><b>Boundary transition</b> — {@code Shelley/Rules/Newpp.hs:116-135} ({@code updatePpup}):
 *       after reading off the winner, clear {@code proposals} and promote {@code futureProposals}
 *       into {@code proposals}, leaving {@code futureProposals} empty.
 * </ul>
 *
 * <p><b>Authority (defect T6).</b> A proposal is counted only when it is made under a genesis key
 * and the transaction is signed by that key's current delegate. The state holds the genesis
 * delegations ({@link GenesisDelegations}: {@code dsGenDelegs} and the pending re-delegations) and
 * {@link #collect} judges every update against them and against the witnesses of its transaction:
 * {@code Map.isSubmapOfBy (\_ _ -> True) pup genDelegs ?! NonGenesisUpdatePPUP} ({@code
 * Shelley/Rules/Ppup.hs:163-168} at {@code a8202cd7f3}; {@code :166-171} at {@code
 * cardano-ledger-conway-1.22.1.0}) and {@code witsVKeyNeededGenDelegs} ({@code
 * Shelley/UTxO.hs:188-201}; {@code :200-213}). An update that fails either is refused with an
 * {@link IllegalArgumentException}: upstream it fails its transaction, so no valid block carries
 * it, and a fold that tallied it would enact parameters no genesis quorum voted for. The
 * delegations move as upstream moves them: a genesis-key delegation certificate ({@link
 * #delegateGenesisKeys}) and the tick that adopts it ({@link #adoptGenesisDelegations}).
 *
 * <p><b>Deviations, and why they are byte-safe here.</b> bean folds <em>accepted</em> blocks, whose
 * txs already passed the full Shelley PPUP rule upstream, so the checks of that rule that only
 * restate what a genesis quorum signed are not repeated:
 *
 * <ul>
 *   <li>The {@code pvCanFollow} protocol-version check gates <em>acceptance</em> of an update the
 *       genesis delegates signed; it is not made here. For the same reason {@code updatePpup}'s
 *       "reset {@code futureProposals} unless all can follow" branch never fires on accepted
 *       history, so the promotion here is unconditional.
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

  /** Who signs for each genesis key, and the re-delegations waiting to take effect. */
  private final GenesisDelegations genesisDelegations;

  private PreConwayUpdateState(
      long stabilityWindow,
      long updateQuorum,
      Map<String, ParamsUpdate> proposals,
      Map<String, ParamsUpdate> futureProposals,
      GenesisDelegations genesisDelegations) {
    this.stabilityWindow = stabilityWindow;
    this.updateQuorum = updateQuorum;
    this.genesisDelegations = genesisDelegations;
    // Defensive immutable copies. Map.copyOf keeps no order: its iteration order differs between
    // JVM runs, so nothing here may depend on it (the tally does not; see tally()).
    this.proposals = Map.copyOf(proposals);
    this.futureProposals = Map.copyOf(futureProposals);
  }

  /**
   * The initial (empty) state for a network with security parameter {@code k}, active-slot
   * coefficient {@code f}, genesis {@code updateQuorum} and genesis delegations, all from
   * shelley-genesis. The stability window is derived as {@code ceiling(3k/f)} ({@code
   * Shelley/StabilityWindow.hs}).
   *
   * @param securityParam shelley-genesis {@code securityParam} (k), &gt; 0
   * @param activeSlotCoeff shelley-genesis {@code activeSlotsCoeff} (f) as an exact rational, &gt;
   *     0
   * @param updateQuorum shelley-genesis {@code updateQuorum} (mainnet 5), &gt; 0
   * @param genesisDelegations shelley-genesis {@code genDelegs}: the keys that may propose and who
   *     signs for each ({@link GenesisDelegations#NONE} for a network without any: no update is
   *     ever collected)
   * @throws IllegalArgumentException if {@code updateQuorum} is not positive, the same refusal as
   *     {@link #restore}: {@link #tally} keeps every update with {@code >= updateQuorum} votes, so
   *     a quorum of 0 or less would be met by any single proposal ({@code sgUpdateQuorum} is a
   *     {@code Word64} upstream, and {@code validateGenesis} wants it above half the genesis nodes,
   *     {@code Shelley/Genesis.hs:317, 757-762})
   */
  public static PreConwayUpdateState initial(
      long securityParam,
      Ratio activeSlotCoeff,
      long updateQuorum,
      GenesisDelegations genesisDelegations) {
    if (updateQuorum <= 0) {
      throw new IllegalArgumentException("updateQuorum must be positive: " + updateQuorum);
    }
    Objects.requireNonNull(genesisDelegations, "genesisDelegations");
    return new PreConwayUpdateState(
        computeStabilityWindow(securityParam, activeSlotCoeff),
        updateQuorum,
        Map.of(),
        Map.of(),
        genesisDelegations);
  }

  /**
   * Restore an exact checkpointed state without re-deriving its network parameters or replaying
   * proposals through the epoch-routing rule.
   *
   * <p>The proposal maps are defensively copied by the constructor. This factory deliberately has
   * no defaults: all five state fields must be supplied by the checkpoint decoder. A state without
   * its genesis delegations cannot judge an update, so there is no way to restore one.
   */
  public static PreConwayUpdateState restore(
      long stabilityWindow,
      long updateQuorum,
      Map<String, ParamsUpdate> proposals,
      Map<String, ParamsUpdate> futureProposals,
      GenesisDelegations genesisDelegations) {
    if (stabilityWindow <= 0) {
      throw new IllegalArgumentException("stabilityWindow must be positive: " + stabilityWindow);
    }
    if (updateQuorum <= 0) {
      throw new IllegalArgumentException("updateQuorum must be positive: " + updateQuorum);
    }
    Objects.requireNonNull(proposals, "proposals");
    Objects.requireNonNull(futureProposals, "futureProposals");
    Objects.requireNonNull(genesisDelegations, "genesisDelegations");
    return new PreConwayUpdateState(
        stabilityWindow, updateQuorum, proposals, futureProposals, genesisDelegations);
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
   * <p>Before anything is stored the update is judged ({@link
   * GenesisDelegations#requireProposers}): every proposer is a genesis key ({@code
   * NonGenesisUpdatePPUP}, {@code Shelley/Rules/Ppup.hs:163-168} at {@code a8202cd7f3}; {@code
   * :166-171} at {@code cardano-ledger-conway-1.22.1.0}) and the current delegate of every proposer
   * signed the transaction ({@code witsVKeyNeededGenDelegs}, {@code Shelley/UTxO.hs:188-201};
   * {@code :200-213}). The delegations are the state's own, as of the last {@link
   * #adoptGenesisDelegations}: a certificate of the same transaction or block does not change them.
   *
   * <p>{@code tooLate = firstSlotNextEpoch - 2·stabilityWindow}, clamped at 0 ({@code *-}). A block
   * at {@code blockSlot < tooLate} is early enough for a current-epoch change, so the update merges
   * into {@link #proposals} and its {@link Update#targetEpoch()} must equal {@code currentEpoch};
   * from {@code tooLate} onward the change can only land next epoch, so it merges into {@link
   * #futureProposals} and its target must be {@code currentEpoch + 1}. Merge is per-genesis-key
   * last-write-wins.
   *
   * @param update the decoded {@code update} field ({@link UpdateProposals#fromTxBody})
   * @param witnesses the witnesses of the transaction that carries the update ({@link
   *     GenesisDelegations.Witnesses#notSupplied()} when the caller has none: every proposal is
   *     then refused)
   * @param blockSlot the slot of the block carrying this tx
   * @param currentEpoch the epoch of {@code blockSlot}
   * @param firstSlotNextEpoch the first slot of {@code currentEpoch + 1}
   * @throws IllegalArgumentException if a proposer is no genesis key, if a proposer's delegate did
   *     not sign the transaction, or if the update's target epoch does not match the slot's window
   *     (each fails the transaction upstream — see the class doc)
   */
  public PreConwayUpdateState collect(
      Update update,
      GenesisDelegations.Witnesses witnesses,
      long blockSlot,
      long currentEpoch,
      long firstSlotNextEpoch) {
    genesisDelegations.requireProposers(update.byGenesisKey().keySet(), witnesses);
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

  // ---- genesis delegations (Deleg.hs, Tick.hs) -----------------------------------------------

  /**
   * The state once the chain has ticked to {@code slot}: every pending genesis delegation whose
   * slot has come is adopted ({@link GenesisDelegations#adopt}, {@code adoptGenesisDelegs}). Run it
   * for a block before the block's transactions are folded.
   */
  public PreConwayUpdateState adoptGenesisDelegations(long slot) {
    GenesisDelegations adopted = genesisDelegations.adopt(slot);
    return adopted == genesisDelegations ? this : withGenesisDelegations(adopted);
  }

  /**
   * Fold the {@code genesis_key_delegation} certificates of one transaction of a block at {@code
   * blockSlot}, in body order ({@link GenesisDelegations#delegate}): each new delegate takes effect
   * {@link #stabilityWindow} slots later, by {@link #adoptGenesisDelegations}.
   *
   * @param witnesses the witnesses of the transaction that carries the certificates
   * @throws IllegalArgumentException if a certificate names no genesis key, repeats another genesis
   *     key's delegate or VRF key, or is not signed by its genesis key
   */
  public PreConwayUpdateState delegateGenesisKeys(
      List<GenesisDelegations.Certificate> certificates,
      GenesisDelegations.Witnesses witnesses,
      long blockSlot) {
    GenesisDelegations next = genesisDelegations;
    for (GenesisDelegations.Certificate certificate : certificates) {
      next = next.delegate(certificate, witnesses, blockSlot, stabilityWindow);
    }
    return next == genesisDelegations ? this : withGenesisDelegations(next);
  }

  // ---- tally (Ppup.hs votedFuturePParams) ----------------------------------------------------

  /**
   * The genesis-quorum winner among the current-epoch {@link #proposals}, or empty if none clears
   * the quorum ({@code votedFuturePParams}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-227} at {@code a8202cd7f3};
   * {@code :217-230} at {@code cardano-ledger-conway-1.22.1.0}). Proposals are grouped by their
   * decoded value ({@link ParamsUpdate#values()}), as the upstream {@code Map (PParamsUpdate era)
   * Word64} groups them: two votes that spell one value in different bytes are two votes for that
   * value. A value with {@code >= updateQuorum} votes wins. Because a valid quorum exceeds half the
   * genesis nodes at most one value can qualify, so a single winner (or empty) is returned; a
   * sub-majority quorum admitting two or more distinct winners yields empty, matching the
   * reference's {@code [ppu] <- Just $ Map.keys consensus}.
   *
   * <p><b>Which bytes win.</b> Upstream enacts the value: {@code applyPPUpdates pp ppu} sets each
   * voted field of the parameters to its decoded value, and no byte of a proposal is kept. This
   * fold enacts the bytes of the returned update ({@code
   * LedgerAccountingPreConwayState.atEpochBoundary}), so when the winning value was voted in more
   * than one spelling the returned one is fixed by rule: the vote with the shortest {@link
   * ParamsUpdate#rawBytes()}, and among the shortest the least in unsigned byte order. The rule
   * depends on the set of votes only, not on which genesis key cast which and not on the iteration
   * order of a map, so two folds of one chain enact the same bytes. It takes the spelling the
   * Haskell encoder writes (definite lengths, the shortest head of every integer, ascending keys,
   * reduced ratios) whenever a vote uses it: every other spelling of that value is longer, or as
   * long and greater.
   */
  public Optional<ParamsUpdate> tally() {
    // Invert genKeyHash -> ParamsUpdate into value -> vote count, keeping one spelling per value.
    Map<SortedMap<Integer, Object>, Integer> votes = new HashMap<>();
    Map<SortedMap<Integer, Object>, ParamsUpdate> spellings = new HashMap<>();
    for (ParamsUpdate vote : proposals.values()) {
      SortedMap<Integer, Object> value = vote.values();
      votes.merge(value, 1, Integer::sum);
      spellings.merge(value, vote, PreConwayUpdateState::firstSpelling);
    }
    ParamsUpdate winner = null;
    int winners = 0;
    for (Map.Entry<SortedMap<Integer, Object>, Integer> e : votes.entrySet()) {
      if (e.getValue() >= updateQuorum) {
        winner = spellings.get(e.getKey());
        winners++;
      }
    }
    return winners == 1 ? Optional.of(winner) : Optional.empty();
  }

  /**
   * Of two spellings of one value, the one {@link #tally} lets stand for it: the shorter, and of
   * two equally long the lesser in unsigned byte order. Two updates this cannot order are the same
   * bytes.
   */
  private static ParamsUpdate firstSpelling(ParamsUpdate left, ParamsUpdate right) {
    byte[] leftBytes = left.rawBytes();
    byte[] rightBytes = right.rawBytes();
    int order =
        leftBytes.length != rightBytes.length
            ? Integer.compare(leftBytes.length, rightBytes.length)
            : Arrays.compareUnsigned(leftBytes, rightBytes);
    return order <= 0 ? left : right;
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
        new PreConwayUpdateState(
            stabilityWindow, updateQuorum, futureProposals, Map.of(), genesisDelegations);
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
    return new PreConwayUpdateState(
        stabilityWindow, updateQuorum, newProposals, futureProposals, genesisDelegations);
  }

  private PreConwayUpdateState withFutureProposals(Map<String, ParamsUpdate> newFuture) {
    return new PreConwayUpdateState(
        stabilityWindow, updateQuorum, proposals, newFuture, genesisDelegations);
  }

  private PreConwayUpdateState withGenesisDelegations(GenesisDelegations delegations) {
    return new PreConwayUpdateState(
        stabilityWindow, updateQuorum, proposals, futureProposals, delegations);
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

  /** Who signs for each genesis key, and the re-delegations waiting to take effect. */
  public GenesisDelegations genesisDelegations() {
    return genesisDelegations;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof PreConwayUpdateState other
        && stabilityWindow == other.stabilityWindow
        && updateQuorum == other.updateQuorum
        && proposals.equals(other.proposals)
        && futureProposals.equals(other.futureProposals)
        && genesisDelegations.equals(other.genesisDelegations);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        stabilityWindow, updateQuorum, proposals, futureProposals, genesisDelegations);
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
        + ", genesisDelegations="
        + genesisDelegations
        + '}';
  }
}
