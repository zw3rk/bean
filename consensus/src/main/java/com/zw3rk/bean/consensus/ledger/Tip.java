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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * One immutable value per applied or popped frame: the cheap, lock-free summary of the live
 * ledger's tip. {@link LiveLedger#tip()} reads it from one volatile field (ZD56).
 *
 * <p>{@code accountsVersion} is {@code RewardAccountView.Accounts.version()}, so the mempool's
 * stale-view check keeps working ({@code AnchoredBranchLedger:601}).
 *
 * <p>{@link #epochNonceFor(long)} is present from the first applied block at or past the freeze of
 * epoch {@code e}'s nonce (the randomness stabilisation window before {@code e}) for {@code e =
 * epoch + 1}, and always for {@code e = epoch}. {@code LeadershipScheduleProvider:504-505} still
 * gates on its own {@code epochNonceStable}.
 *
 * @param point the tip point
 * @param blockNo the tip's block number
 * @param epoch the ledger's current epoch
 * @param protocolMajor the protocol major version in force
 * @param header the Praos header state at the tip
 * @param accountsVersion {@code RewardAccountView.Accounts.version()} at the tip
 * @param treasury the treasury in lovelace, empty before the ledger knows it
 * @param sigmaReady whether the σ-dependent state is ready for leader election
 * @param epochNonces the η snapshot the tip was published with (S4b: one {@code
 *     HeaderMonitor.EpochSnapshot} per adoption, so the forge reads the freeze rule from the
 *     adopted tip instead of the live monitor)
 */
public record Tip(
    LedgerPoint point,
    long blockNo,
    long epoch,
    int protocolMajor,
    HeaderState header,
    long accountsVersion,
    OptionalLong treasury,
    boolean sigmaReady,
    EpochNonces epochNonces) {

  /**
   * The η snapshot a tip carries: the epoch it was published for, that epoch's η, the next
   * epoch's projected η, and whether that projection is frozen (the randomness stabilisation
   * window has passed at the tip). The rule mirrors {@code HeaderMonitor.EpochSnapshot#forEpoch}
   * without depending on node state; an unfed monitor ({@code --peers} in L0) publishes epoch
   * {@code -1} with neutral nonces, for which every non-negative epoch is empty.
   */
  public record EpochNonces(long epoch, byte[] live, byte[] next, boolean nextFrozen) {
    /** η for {@code wanted}: this epoch's, or the immediate next epoch's once frozen. */
    public Optional<byte[]> forEpoch(long wanted) {
      if (wanted == epoch) {
        return Optional.of(live.clone());
      }
      if (wanted == epoch + 1 && nextFrozen) {
        return Optional.of(next.clone());
      }
      return Optional.empty();
    }
  }

  /**
   * The epoch nonce for epoch {@code e}, or empty while it is not yet determined (see the class
   * comment for the instant it first appears).
   */
  public Optional<byte[]> epochNonceFor(long e) {
    return epochNonces.forEpoch(e);
  }
}
