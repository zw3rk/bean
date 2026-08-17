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
package com.zw3rk.bean.consensus.leios;

/**
 * The Linear Leios protocol parameters (CIP-0164 §10) and the timing arithmetic they imply. Values
 * are governance-tunable; the <em>arithmetic</em> here (the equivocation window, the certificate
 * deadline, the mempool floor) is stable, so this is freeze-independent — only the parameter values
 * are PIN-AT-BUILD.
 *
 * <ul>
 *   <li>{@code lHdr} / {@code lVote} / {@code lDiff} — header-diffusion, voting and post-vote
 *       diffusion periods, in slots.
 *   <li>{@code sizeRb} / {@code sizeEb} / {@code sizeEbTx} — max RB size, max EB-structure size,
 *       and max total size of EB-referenced transactions, in bytes.
 *   <li>{@code sigmaC} (= {@code sigmaCNum/sigmaCDen}) — committee stake coverage; {@code tau} (=
 *       {@code tauNum/tauDen}) — quorum threshold. Both fractions in {@code (0, 1]}.
 * </ul>
 *
 * <p>Timing is measured in slots from the RB that announced an EB: voting may not begin until the
 * {@code 3·L_hdr} equivocation window elapses, and the certifying RB must land within {@code
 * 3·L_hdr + L_vote + L_diff} slots. See {@code lode/research/leios/cip-0164.md} §6.
 */
public record LeiosParams(
    long lHdr,
    long lVote,
    long lDiff,
    long sizeRb,
    long sizeEb,
    long sizeEbTx,
    long sigmaCNum,
    long sigmaCDen,
    long tauNum,
    long tauDen) {

  public LeiosParams {
    requirePositive(lHdr, "lHdr");
    requirePositive(lVote, "lVote");
    requirePositive(lDiff, "lDiff");
    requirePositive(sizeRb, "sizeRb");
    requirePositive(sizeEb, "sizeEb");
    requirePositive(sizeEbTx, "sizeEbTx");
    requireFraction(sigmaCNum, sigmaCDen, "σ_c");
    requireFraction(tauNum, tauDen, "τ");
  }

  /**
   * The forge-side minimum announcement→certification slot gap of the Leios-testnet respin
   * (prototype-2026w27): a block may certify its parent's EB announcement only when {@code
   * currentSlot − parentSlot > 10} ({@code LeiosDemoTypes.hs minCertificationGap} — an upstream
   * constant, not a governance parameter, hence a constant here too). See {@code
   * lode/research/leios/respin-wire-2026-07.md} §"The certify rule".
   */
  public static final long MIN_CERTIFICATION_GAP = 10;

  /** The equivocation-detection window in slots: voting must not start before {@code 3·L_hdr}. */
  public long equivocationWindow() {
    return 3 * lHdr;
  }

  /** The earliest slot at which voting may begin for an EB announced at {@code announceSlot}. */
  public long votingOpensAt(long announceSlot) {
    return announceSlot + equivocationWindow();
  }

  /** Whether voting is open at {@code now} for an EB announced at {@code announceSlot}. */
  public boolean votingOpen(long announceSlot, long now) {
    return now >= votingOpensAt(announceSlot);
  }

  /**
   * The LAST slot at which a vote may still be cast for an EB announced at {@code announceSlot}:
   * {@code announceSlot + 3·L_hdr + L_vote} (inclusive) — the upstream {@code LeiosVoting.hs}
   * {@code deadlineSlot = aw + lHdrWaitSlots + lVoteWindowSlots}, past which a pending vote is
   * dropped as {@code TooLate}. On the respin net ({@code L_hdr=1, L_vote=4}) the window is {@code
   * [announce+3, announce+7]}.
   */
  public long voteDeadlineSlot(long announceSlot) {
    return votingOpensAt(announceSlot) + lVote;
  }

  /**
   * Whether {@code now} lies inside the vote window {@code [announceSlot + 3·L_hdr, announceSlot +
   * 3·L_hdr + L_vote]} (both ends inclusive) for an EB announced at {@code announceSlot}.
   */
  public boolean withinVoteWindow(long announceSlot, long now) {
    return votingOpen(announceSlot, now) && now <= voteDeadlineSlot(announceSlot);
  }

  /**
   * Slots from the announcing RB by which the certifying RB must land: {@code
   * 3·L_hdr+L_vote+L_diff}.
   */
  public long certInclusionWindow() {
    return equivocationWindow() + lVote + lDiff;
  }

  /**
   * The last slot at which a certificate for an EB announced at {@code announceSlot} may be
   * included.
   */
  public long certDeadlineSlot(long announceSlot) {
    return announceSlot + certInclusionWindow();
  }

  /** Whether {@code now} is still within the certificate-inclusion deadline. */
  public boolean withinCertDeadline(long announceSlot, long now) {
    return now <= certDeadlineSlot(announceSlot);
  }

  /** The minimum mempool capacity in bytes the spec requires: {@code 2·(S_RB + S_EB-tx)}. */
  public long minMempoolBytes() {
    return 2 * (sizeRb + sizeEbTx);
  }

  private static void requirePositive(long v, String name) {
    if (v <= 0) {
      throw new IllegalArgumentException(name + " must be positive: " + v);
    }
  }

  private static void requireFraction(long num, long den, String name) {
    if (den <= 0 || num <= 0 || num > den) {
      throw new IllegalArgumentException(
          name + " must be a fraction in (0,1], got " + num + "/" + den);
    }
  }
}
