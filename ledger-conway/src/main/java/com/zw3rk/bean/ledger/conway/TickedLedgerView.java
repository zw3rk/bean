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

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * What a block judge reads of the cert/stake/pool state, as it stands <b>after</b> the epoch
 * transition into {@link #epoch} and <b>before</b> any transaction of that epoch.
 *
 * <p>Upstream ticks the ledger to a block's slot before it judges the block (cardano-ledger {@code
 * a8202cd7f3}, {@code Shelley/Rules/Tick.hs}: NEWEPOCH runs before BBODY), so the first block of an
 * epoch is judged against the rewards the boundary paid, the pools it retired and the treasury it
 * left. bean applies that transition inside the fold of the first block of the epoch, so a judge
 * that runs before the fold needs this view: the SAME transition, run on the live state and undone
 * ({@link LedgerState#dryRun}), with the answers for the accounts and pools the judged blocks touch
 * copied out in between.
 *
 * <p><b>The governance outcome of the boundary.</b> The live fold asks the RATIFY monitor what the
 * boundary enacts and removes, and that question changes the monitor's state. A14: the view is run
 * with the same outcome, answered by a question that changes nothing, whenever such an answer
 * exists ({@link #governanceOutcome}); the transition then credits the enacted treasury withdrawals
 * and the returned proposal deposits, and the treasury of the view is the one the fold will leave.
 *
 * <p><b>What the view does not hold.</b> When {@link #governanceInputs} is true and {@link
 * #governanceOutcome} is false (no such answer: a monitor that would tally a capture of its own, or
 * an advance of more than one epoch), the transition is run without that outcome, and two things
 * are not settled by this view, so a judge must not rule on them: the reward balance of an account
 * an enactment can still credit ({@link #governancePendingAccounts} for a returned proposal
 * deposit; the judge adds the targets of the tabled treasury withdrawals), and the treasury.
 *
 * @param fromEpoch the epoch the state had folded into when the view was taken
 * @param epoch the epoch the transition entered
 * @param accounts registration and reward balance of the requested reward credentials
 * @param certState stake registration, deposits and pool membership of the requested credentials
 *     and pools
 * @param vrfOwners for each requested query, the other pool holding that VRF key hash
 * @param blsOwners for each requested query, the other pool holding that BLS key hash
 * @param treasury the treasury after the transition, or empty when the pots are not tracked
 * @param governanceInputs whether the live fold takes a governance outcome at the boundary
 * @param governancePendingAccounts the deposit-return credential of every proposal that was pending
 *     before the transition
 * @param governanceOutcome whether the transition was run with the governance outcome the live fold
 *     takes, so that the treasury is settled even when {@code governanceInputs} is true
 */
public record TickedLedgerView(
    long fromEpoch,
    long epoch,
    RewardAccountView.Accounts accounts,
    CertState certState,
    Map<VrfQuery, Optional<String>> vrfOwners,
    Map<BlsQuery, Optional<String>> blsOwners,
    OptionalLong treasury,
    boolean governanceInputs,
    Set<Credential> governancePendingAccounts,
    boolean governanceOutcome) {

  public TickedLedgerView {
    vrfOwners = Map.copyOf(vrfOwners);
    blsOwners = Map.copyOf(blsOwners);
    governancePendingAccounts = Set.copyOf(governancePendingAccounts);
  }

  /**
   * A view built before the BLS seam: no BLS ownership answers (every BLS question reads as
   * unclaimed, the fail-open the rule takes without a source).
   */
  public TickedLedgerView(
      long fromEpoch,
      long epoch,
      RewardAccountView.Accounts accounts,
      CertState certState,
      Map<VrfQuery, Optional<String>> vrfOwners,
      OptionalLong treasury,
      boolean governanceInputs,
      Set<Credential> governancePendingAccounts,
      boolean governanceOutcome) {
    this(
        fromEpoch,
        epoch,
        accounts,
        certState,
        vrfOwners,
        Map.of(),
        treasury,
        governanceInputs,
        governancePendingAccounts,
        governanceOutcome);
  }

  /** A view of a transition run without the boundary's governance outcome. */
  public TickedLedgerView(
      long fromEpoch,
      long epoch,
      RewardAccountView.Accounts accounts,
      CertState certState,
      Map<VrfQuery, Optional<String>> vrfOwners,
      OptionalLong treasury,
      boolean governanceInputs,
      Set<Credential> governancePendingAccounts) {
    this(
        fromEpoch,
        epoch,
        accounts,
        certState,
        vrfOwners,
        treasury,
        governanceInputs,
        governancePendingAccounts,
        false);
  }

  /**
   * One question of {@link LedgerValidator.PoolVrfKeyHashSource}: which pool other than {@code
   * poolIdHex} holds {@code vrfKeyHashHex}.
   */
  public record VrfQuery(String vrfKeyHashHex, String poolIdHex) {}

  /**
   * One question of {@link LedgerValidator.PoolBlsKeyHashSource}: which pool other than {@code
   * poolIdHex} holds the BLS key hashing to {@code blsKeyHashHex} (blake2b-256 over the canonical
   * 192-byte key).
   */
  public record BlsQuery(String blsKeyHashHex, String poolIdHex) {}

  /**
   * The BLS ownership question a pool registration asks, or empty when the registration carries
   * no BLS slot or its key does not decode: the rule fails open there too, so the ticked view
   * asks nothing there either.
   */
  public static Optional<BlsQuery> blsQueryFor(Cert.PoolRegister reg) {
    try {
      Optional<byte[]> slot = reg.leiosKeySlot();
      if (slot.isEmpty()) {
        return Optional.empty();
      }
      com.zw3rk.bean.cbor.CborReader r =
          new com.zw3rk.bean.cbor.CborReader(
              java.lang.foreign.MemorySegment.ofArray(slot.get()));
      r.readArrayHeader();
      byte[] publicKey =
          com.zw3rk.bean.cbor.CborSegments.bytes(r.readByteString()).clone();
      byte[] canonical = com.zw3rk.bean.crypto.BlsVote.canonicalPublicKeyW49(publicKey);
      return Optional.of(
          new BlsQuery(
              java.util.HexFormat.of()
                  .formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(canonical)),
              java.util.HexFormat.of().formatHex(reg.poolId())));
    } catch (RuntimeException undecodable) {
      return Optional.empty();
    }
  }

  /**
   * What to resolve on the ticked state. The lists name everything the judged blocks touch, because
   * the ticked state exists only while the view is taken.
   *
   * @param slot the slot of the first judged block; the transition is the one its fold would run
   * @param dijkstraBlock whether that block is a Dijkstra block (the EPOCH rule is the era's)
   * @param rewardCredentials the reward accounts the blocks withdraw from
   * @param certCredentials the stake and DRep credentials their certificates and proposals name
   * @param poolIds the pools their certificates register
   * @param vrfQueries the VRF ownership questions their pool registrations ask
   * @param blsQueries the BLS ownership questions their pool registrations ask
   * @param closure the transaction entries of the Endorser Block closure the first judged block
   *     certifies, in closure order, or empty. The fold applies a certified closure onto the
   *     unticked parent state and only then ticks the epoch (ouroboros-consensus {@code 27fa649
   *     Storage/LedgerDB/Forker.hs:650-661}), so the view applies them in that order too (Q8).
   */
  public record Request(
      long slot,
      boolean dijkstraBlock,
      Collection<Credential> rewardCredentials,
      Collection<Credential> certCredentials,
      Collection<String> poolIds,
      Collection<VrfQuery> vrfQueries,
      Collection<BlsQuery> blsQueries,
      List<byte[]> closure) {

    public Request {
      rewardCredentials = List.copyOf(rewardCredentials);
      certCredentials = List.copyOf(certCredentials);
      poolIds = List.copyOf(poolIds);
      vrfQueries = List.copyOf(vrfQueries);
      blsQueries = List.copyOf(blsQueries);
      closure = List.copyOf(closure);
    }

    /** A request built before the BLS seam: no BLS ownership questions. */
    public Request(
        long slot,
        boolean dijkstraBlock,
        Collection<Credential> rewardCredentials,
        Collection<Credential> certCredentials,
        Collection<String> poolIds,
        Collection<VrfQuery> vrfQueries,
        List<byte[]> closure) {
      this(
          slot,
          dijkstraBlock,
          rewardCredentials,
          certCredentials,
          poolIds,
          vrfQueries,
          List.of(),
          closure);
    }

    /** A request for a block that certifies no closure (every pre-Q8 caller). */
    public Request(
        long slot,
        boolean dijkstraBlock,
        Collection<Credential> rewardCredentials,
        Collection<Credential> certCredentials,
        Collection<String> poolIds,
        Collection<VrfQuery> vrfQueries) {
      this(
          slot,
          dijkstraBlock,
          rewardCredentials,
          certCredentials,
          poolIds,
          vrfQueries,
          List.of());
    }
  }

  /** The state that can be ticked: the live ledger-state tracker. */
  public interface Source {

    /** The epoch the state has folded into, or negative before it is seeded. */
    long currentEpoch();

    /**
     * The view for {@code request}, or empty when the request's slot is not past an epoch boundary
     * the state has yet to cross, or the transition cannot be run and undone here. The state is the
     * same before and after the call, and so is every source of the governance outcome it asks.
     */
    Optional<TickedLedgerView> tickedView(Request request);

    /**
     * The pools whose registration the boundary into {@code epoch} changes: those whose retirement
     * takes effect at or before it (the transition removes them and refunds their deposit) and
     * those with a staged re-registration (the transition makes its parameters and VRF key the
     * active ones). Read-only, and cheap: it does not run the transition.
     */
    Set<String> poolsChangedAtBoundary(long epoch);

    /**
     * D12: the handle on the real transition into {@code enteredEpoch} that ran on the state at
     * {@code parent}, when this source still pins it (see {@link BoundaryViewHandle}). Read-only
     * and lock-free: it takes no monitor of the state, so a judge on another thread can ask it
     * without waiting for a fold. Empty by default and when the boundary is not retained.
     */
    default Optional<BoundaryViewHandle> boundaryView(long enteredEpoch, LedgerPoint parent) {
      return Optional.empty();
    }
  }
}
