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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.util.Optional;

/**
 * From-genesis leadership decision (HE-A4 σ-threshold — the leadership half that pairs with the VRF
 * + nonce chain already verified by {@link com.zw3rk.bean.consensus.GenesisVrfReplay}). It
 * composes the TPraos overlay schedule ({@link OverlayLeadership}) with the Praos stake VRF lottery
 * ({@link LeaderElection#isLeader}). For a settled block at {@code slot} issued by {@code
 * issuerColdKeyHash} with the VRF-derived {@code leaderValue}:
 *
 * <ul>
 *   <li><b>Overlay slot</b> — the {@code d}-schedule assigns it to a federated genesis delegate, so
 *       the issuer must be exactly that delegate; the stake threshold does not apply
 *       (BFT-produced).
 *   <li><b>Stake slot</b> — the issuer must have an entry in the stake distribution (upstream's
 *       {@code VRFKeyUnknown} otherwise), and its leader value must clear its relative-stake
 *       threshold: {@code isLeader(leaderValue, sigma, f)}.
 * </ul>
 *
 * <p>The settled chain is the accept oracle: <b>0 false-rejects</b> ({@code leads == false} on a
 * canonical block) across the validated window is the gate — exactly mirroring the {@code
 * GenesisVrfReplay} accept test.
 *
 * <p><b>Scope — first increment.</b> Exact at {@code d == 1} (every block is overlay — e.g. Preview
 * at genesis) and {@code d == 0} (every block is stake-elected). The {@code 0 < d < 1}
 * decentralisation transition needs the exact-rational overlay-vs-stake split <em>and</em> the
 * <b>per-epoch</b> {@code d} — it falls 1→0 via pre-Conway pparam updates (which the from-genesis
 * replay tracks), whereas {@link OverlayLeadership#expectedActiveOverlayDelegate} reads the genesis
 * {@code d} today. Threading per-epoch {@code d} through the overlay schedule is the next
 * increment; until then callers must restrict the window to a constant-{@code d} region.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by tests and integration tests
 * only — it has no main-source caller at all. Its output is a leadership-schedule report — a
 * <b>harness result, not consensus evidence</b>: the node never consults it to accept, reject,
 * forge or serve anything, and a divergence here cannot by itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class GenesisLeadership {

  private GenesisLeadership() {}

  /**
   * Whether {@code issuerColdKeyHash} legitimately leads {@code slot}. {@code sigma} is the
   * relative active stake, for the leadership epoch, of an issuer that <em>is</em> in the stake
   * distribution (ignored on overlay slots); {@code activeSlotCoeff} is f. A caller whose lookup
   * found no entry for the issuer says so through {@link #leads(long, String, BigInteger, Ratio,
   * Ratio, double, ShelleyGenesis, boolean)}: a stake of zero does not say it.
   */
  public static boolean leads(
      long slot,
      String issuerColdKeyHash,
      BigInteger leaderValue,
      Ratio sigma,
      Ratio activeSlotCoeff,
      ShelleyGenesis genesis) {
    return leads(
        slot,
        issuerColdKeyHash,
        leaderValue,
        sigma,
        activeSlotCoeff,
        genesis.decentralisationParam(),
        genesis);
  }

  /**
   * As {@link #leads(long, String, BigInteger, Ratio, Ratio, ShelleyGenesis)} but with the
   * <b>per-epoch</b> decentralisation parameter {@code d} (the value in force for {@code slot}'s
   * epoch, not the genesis value) — required for a from-genesis check past the first epoch, since
   * {@code d} falls 1→0 across the chain.
   */
  public static boolean leads(
      long slot,
      String issuerColdKeyHash,
      BigInteger leaderValue,
      Ratio sigma,
      Ratio activeSlotCoeff,
      double d,
      ShelleyGenesis genesis) {
    return leads(slot, issuerColdKeyHash, leaderValue, sigma, activeSlotCoeff, d, genesis, false);
  }

  /**
   * As above, with the outcome of the caller's lookup of the issuer in the stake distribution of
   * the leadership epoch: {@code issuerAbsent} says it found <b>no entry</b>. On a stake slot such
   * an issuer does not lead, whatever {@code sigma}, the leader value and f are (defect C26).
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs}: a slot the overlay
   * schedule does not claim goes to {@code praosVrfChecks} ({@code :263-265}), whose first step is
   * the lookup, {@code Nothing -> throwError $ VRFKeyUnknown hk} ({@code :203-206}); the leader
   * value comes after it ({@code :212-214}). An active overlay slot goes to {@code pbftVrfChecks}
   * ({@code :268-274}), which does not consult the pool distribution, so the flag is not read
   * there.
   */
  public static boolean leads(
      long slot,
      String issuerColdKeyHash,
      BigInteger leaderValue,
      Ratio sigma,
      Ratio activeSlotCoeff,
      double d,
      ShelleyGenesis genesis,
      boolean issuerAbsent) {
    return leads(
        slot,
        issuerColdKeyHash,
        leaderValue,
        sigma,
        activeSlotCoeff,
        OverlayLeadership.expectedActiveOverlayDelegate(slot, d, genesis),
        issuerAbsent);
  }

  /**
   * As the {@code issuerAbsent} form, with the epoch's first slot taken from the network's {@link
   * com.zw3rk.bean.consensus.runtime.EpochSchedule}: the overlay schedule is anchored at the
   * real Shelley epoch start, which on a Byron-prefixed network is not a multiple of the epoch
   * length (ZD210).
   */
  public static boolean leads(
      long slot,
      String issuerColdKeyHash,
      BigInteger leaderValue,
      Ratio sigma,
      Ratio activeSlotCoeff,
      double d,
      ShelleyGenesis genesis,
      boolean issuerAbsent,
      com.zw3rk.bean.consensus.runtime.EpochSchedule epochs) {
    return leads(
        slot,
        issuerColdKeyHash,
        leaderValue,
        sigma,
        activeSlotCoeff,
        OverlayLeadership.expectedActiveOverlayDelegate(slot, d, genesis, epochs),
        issuerAbsent);
  }

  private static boolean leads(
      long slot,
      String issuerColdKeyHash,
      BigInteger leaderValue,
      Ratio sigma,
      Ratio activeSlotCoeff,
      Optional<String> overlayDelegate,
      boolean issuerAbsent) {
    if (overlayDelegate.isPresent()) {
      // Overlay (BFT) slot: the issuer must be the scheduled genesis delegate; stake is irrelevant.
      return overlayDelegate.get().equals(issuerColdKeyHash);
    }
    // Stake slot (d == 0, or a non-active-overlay slot). First the lookup: an issuer with no entry
    // in the stake distribution does not lead (VRFKeyUnknown), and the leader value is not asked.
    // The ledger's leader value is not what refuses such an issuer: at f = 1 it passes for every
    // stake.
    if (issuerAbsent) {
      return false;
    }
    // Then the VRF leader value against the σ threshold of an issuer that is in the distribution.
    return LeaderElection.isLeader(leaderValue, sigma, activeSlotCoeff);
  }
}
