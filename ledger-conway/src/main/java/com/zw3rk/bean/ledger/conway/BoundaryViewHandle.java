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

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A handle on what ONE real epoch transition did to the reward accounts, handed by reference to a
 * judge that cannot run the transition itself (D12 option C; the same primitive serves an ENFORCE
 * judge of the boundary-crossing leg).
 *
 * <p><b>What it is.</b> The ledger-state tracker crosses a boundary only while it folds the first
 * block of the new epoch, and it computes the reward update to do so. This handle keeps that
 * computation: the reward update's own map (by reference, never copied or recomputed) and the few
 * credits the rest of the transition paid to reward accounts (the deposit refunds of reaped pools,
 * the returned proposal deposits, the enacted treasury withdrawals). The balance of a registered
 * account right after the transition is its balance before the transition plus {@link #creditOf}.
 * Registration is not changed by the transition, so a credential registered before it is
 * registered after it, and a credit to an unregistered credential went to the treasury and is in
 * neither map.
 *
 * <p><b>Identity.</b> The transition is a function of the chain up to the last block before the
 * boundary, so a handle is addressed by {@link #parent} (that block's point) and {@link
 * #enteredEpoch}; a competing fork has another parent and never sees this handle.
 *
 * <p><b>Lifetime.</b> Pinned by the tracker for the last few boundaries it folded and released by
 * eviction after that window; a holder keeps it alive only while it judges. It is immutable.
 *
 * <p><b>Not covered.</b> A transition whose frame folded an Endorser Block closure first (the
 * closure's withdrawals drained accounts of the parent state before the transition, so the parent
 * balances plus these credits would overstate them) and a transition that crossed more than one
 * boundary in one fold: the tracker pins no handle for those, and a judge abstains as before.
 *
 * <p><b>Governance.</b> The credits are those of the fold's own RATIFY outcome. The synchronous
 * ticked path still abstains on accounts with pending governance.
 *
 * @param fromEpoch the epoch the state was in before the transition
 * @param enteredEpoch the epoch the transition entered ({@code fromEpoch + 1})
 * @param parent the last point before the boundary: the state the transition ran on
 * @param slot the slot of the block whose fold ran the transition
 * @param updateRewards the reward update's credits, by reference (read-only)
 * @param otherCredits every other credit to a registered reward account the transition paid
 */
public record BoundaryViewHandle(
    long fromEpoch,
    long enteredEpoch,
    LedgerPoint parent,
    long slot,
    Map<Credential, Long> updateRewards,
    Map<Credential, Long> otherCredits) {

  public BoundaryViewHandle {
    // The update map is the tracker's own and is not touched after the fold: kept by reference on
    // purpose (a copy is a million entries on mainnet). The small map is copied.
    otherCredits = Map.copyOf(otherCredits);
  }

  /**
   * What the transition added to {@code c}'s reward balance.
   *
   * @throws ArithmeticException when the sum overflows: there is then no view ({@link #after}
   *     answers empty)
   */
  public long creditOf(Credential c) {
    return Math.addExact(updateRewards.getOrDefault(c, 0L), otherCredits.getOrDefault(c, 0L));
  }

  /**
   * The same accounts as {@code before}, as they stand right after the transition: every
   * registered account carries its credit. Pure. Empty when any sum overflows: no view, the judge
   * abstains.
   */
  public Optional<RewardAccountView.Accounts> after(RewardAccountView.Accounts before) {
    Map<Credential, Long> balances = new HashMap<>();
    for (Map.Entry<Credential, Long> e : before.registeredBalances().entrySet()) {
      try {
        balances.put(e.getKey(), Math.addExact(e.getValue(), creditOf(e.getKey())));
      } catch (ArithmeticException overflow) {
        return Optional.empty();
      }
    }
    return Optional.of(
        new RewardAccountView.Accounts(before.queried(), balances, before.version()));
  }
}
