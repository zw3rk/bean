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

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;

/**
 * The Linear Leios protocol parameters (CIP-0164 §10) and the timing arithmetic they imply. Values
 * are governance-tunable; the <em>arithmetic</em> here (the equivocation window, the EB reservation
 * TTL, the mempool floor) is stable, so this is freeze-independent — only the parameter values are
 * PIN-AT-BUILD.
 *
 * <ul>
 *   <li>{@code lHdr} / {@code lVote} / {@code lDiff} — header-diffusion, voting and post-vote
 *       diffusion periods, in slots.
 *   <li>{@code sizeRb} / {@code sizeEb} / {@code sizeEbTx} — max RB size, max EB-structure size,
 *       and max total size of EB-referenced transactions, in bytes.
 *   <li>{@code sigmaC} (= {@code sigmaCNum/sigmaCDen}) — committee stake coverage; {@code tau} (=
 *       {@code tauNum/tauDen}) — quorum threshold. Both fractions in {@code (0, 1]}.
 *   <li>{@code committeeSize} — {@code N_c}, the governed committee bound of {@code
 *       prototype-2026w36} ({@code leiosCommitteeSize}). {@code 0} means "not governed": {@code
 *       prototype-2026w35} bounds the committee by stake COVERAGE ({@code sigmaC}) instead, and a
 *       size of zero is also the legal w36 value that yields the empty committee.
 *   <li>{@code minCertificationGap} — slots from an EB's announcement to the earliest block that
 *       may certify it. A compiled upstream constant under w35; derived from the governed period
 *       lengths under w36 (see {@link #fromDijkstraGenesis}).
 * </ul>
 *
 * <p>Timing is measured in slots from the RB that announced an EB: voting may not begin until the
 * {@code 3·L_hdr} equivocation window elapses. {@code 3·L_hdr + L_vote + L_diff} is the EB
 * transaction-reservation TTL ({@link #reservationTtl()}), not a certificate deadline: upstream
 * bounds certification only from below ({@link #minCertificationGap}). See {@code
 * lode/research/leios/cip-0164.md} §6.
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
    long tauDen,
    long committeeSize,
    long minCertificationGap,
    long slotLengthMs,
    long enactedSizeEb) {

  public LeiosParams {
    requirePositive(lHdr, "lHdr");
    requirePositive(lVote, "lVote");
    requirePositive(lDiff, "lDiff");
    requirePositive(sizeRb, "sizeRb");
    requirePositive(sizeEb, "sizeEb");
    requirePositive(sizeEbTx, "sizeEbTx");
    requireFraction(sigmaCNum, sigmaCDen, "σ_c");
    requireFraction(tauNum, tauDen, "τ");
    if (committeeSize < 0) {
      throw new IllegalArgumentException("committeeSize must not be negative: " + committeeSize);
    }
    requirePositive(minCertificationGap, "minCertificationGap");
    requirePositive(slotLengthMs, "slotLengthMs");
    requirePositive(enactedSizeEb, "enactedSizeEb");
  }

  /**
   * As the canonical constructor, with {@code enactedSizeEb} equal to {@code sizeEb}: the header
   * size check and the forge/fetch/vote limit are the same number unless a schedule keeps an
   * enacted value above the wire ceiling out ({@link #withEnactedSizeEb}).
   */
  public LeiosParams(
      long lHdr,
      long lVote,
      long lDiff,
      long sizeRb,
      long sizeEb,
      long sizeEbTx,
      long sigmaCNum,
      long sigmaCDen,
      long tauNum,
      long tauDen,
      long committeeSize,
      long minCertificationGap,
      long slotLengthMs) {
    this(
        lHdr,
        lVote,
        lDiff,
        sizeRb,
        sizeEb,
        sizeEbTx,
        sigmaCNum,
        sigmaCDen,
        tauNum,
        tauDen,
        committeeSize,
        minCertificationGap,
        slotLengthMs,
        sizeEb);
  }

  /**
   * The same parameters with the header-path size limit {@code enactedSizeEb}: the network's
   * enacted {@code maxEndorserBlockReferencesSize}. Upstream's {@code LeiosEbTooBig} compares an
   * announced size against the enacted pparam, while the 600,000 B wire ceiling bounds only what
   * can be fetched, so when a schedule keeps an enacted value above the ceiling out ({@link
   * #sizeEb()} stays at the last valid value) the header check must still read the enacted one.
   */
  public LeiosParams withEnactedSizeEb(long enactedSizeEb) {
    return new LeiosParams(
        lHdr,
        lVote,
        lDiff,
        sizeRb,
        sizeEb,
        sizeEbTx,
        sigmaCNum,
        sigmaCDen,
        tauNum,
        tauDen,
        committeeSize,
        minCertificationGap,
        slotLengthMs,
        enactedSizeEb);
  }

  /** The slot length the Leios nets run at (1 s) when a caller does not state one. */
  public static final long DEFAULT_SLOT_LENGTH_MS = 1000;

  /**
   * As the canonical constructor, with the default slot length ({@value #DEFAULT_SLOT_LENGTH_MS}
   * ms). The slot length only feeds the fixed vote window ({@link #fixedVoteWaitSlots()}).
   */
  public LeiosParams(
      long lHdr,
      long lVote,
      long lDiff,
      long sizeRb,
      long sizeEb,
      long sizeEbTx,
      long sigmaCNum,
      long sigmaCDen,
      long tauNum,
      long tauDen,
      long committeeSize,
      long minCertificationGap) {
    this(
        lHdr,
        lVote,
        lDiff,
        sizeRb,
        sizeEb,
        sizeEbTx,
        sigmaCNum,
        sigmaCDen,
        tauNum,
        tauDen,
        committeeSize,
        minCertificationGap,
        DEFAULT_SLOT_LENGTH_MS);
  }

  /**
   * The {@code prototype-2026w35} shape: no governed committee size (the committee is bounded by
   * stake coverage) and the upstream compiled {@link #MIN_CERTIFICATION_GAP}.
   */
  public LeiosParams(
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
    this(
        lHdr,
        lVote,
        lDiff,
        sizeRb,
        sizeEb,
        sizeEbTx,
        sigmaCNum,
        sigmaCDen,
        tauNum,
        tauDen,
        0,
        MIN_CERTIFICATION_GAP);
  }

  /**
   * Build the {@code prototype-2026w36} parameters from the network's {@code dijkstra-genesis.json}
   * and its {@code slotLength}.
   *
   * <p><b>THE UNIT TRAP.</b> The three period lengths are {@code Milliseconds32} upstream
   * (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:345-347}) while every field of this
   * record is a SLOT COUNT. Reading a millisecond figure as a slot count would open the vote window
   * thousands of slots late and certify nothing, so the conversion happens exactly here, once,
   * against the network's own slot length.
   *
   * <p>Each period rounds UP: a partially elapsed slot has not elapsed. The certification gap is a
   * single ceiling over the TOTAL, not the sum of the rounded parts — upstream is
   *
   * <pre>{@code
   * minCertificationGap slotLength pp = SlotNo . fromIntegral $ (totalMs + slotMs - 1) `div` slotMs
   *   where totalMs = 3 * ms (pp ^. ppLeiosAnnouncementPeriodLengthL)
   *                 +     ms (pp ^. ppLeiosVotePeriodLengthL)
   *                 +     ms (pp ^. ppLeiosDiffusionPeriodLengthL)
   * }</pre>
   *
   * (ouroboros-consensus {@code 5ed44e5f25b3abb42425d0a6e44947d9fb6f6295}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:2145-2159}). The two differ
   * whenever a period is not a whole number of slots, and the gap is the one that decides whether a
   * certifying block is accepted, so it is derived the upstream way rather than from {@link
   * #reservationTtl()}. rc-2026w41 ({@code 5cc95f4c}) keeps the formula ({@code
   * certificationGapOfPeriods}, {@code LeiosDemoTypes.hs:2658-2676}) and makes it a header check:
   * {@code LeiosCertTooYoung} refuses a certifying header below {@code minCertificationSlot} = the
   * announcing slot plus this gap, the equal slot accepted ({@code
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:292-310}; bean:
   * {@code HeaderValidator.leiosHeaderChecks}).
   *
   * <p>{@code sizeRb} has no Leios-genesis key: the maximum ranking-block body is the Shelley
   * genesis {@code maxBlockBodySize}, which the caller supplies. {@code sigmaC} is left at {@code
   * 1/1} — w36 bounds the committee by {@code committeeSize}, not by coverage.
   *
   * @param announcementPeriodMs {@code leiosAnnouncementPeriodLength} (L_hdr), milliseconds
   * @param votePeriodMs {@code leiosVotePeriodLength} (L_vote), milliseconds
   * @param diffusionPeriodMs {@code leiosDiffusionPeriodLength} (L_diff), milliseconds
   * @param committeeSize {@code leiosCommitteeSize} (N_c); {@code 0} is legal and empties the
   *     committee
   * @param quorumNum {@code leiosQuorumStakeThreshold} (τ) numerator
   * @param quorumDen {@code leiosQuorumStakeThreshold} (τ) denominator
   * @param maxEndorserBlockReferencesSize {@code maxEndorserBlockReferencesSize} (S_EB), bytes
   * @param maxEndorserBlockTxsSize {@code maxEndorserBlockTxsSize} (S_EB-tx), bytes
   * @param sizeRb the Shelley genesis {@code maxBlockBodySize} (S_RB), bytes
   * @param slotLengthMs the Shelley genesis {@code slotLength} in milliseconds
   */
  public static LeiosParams fromDijkstraGenesis(
      long announcementPeriodMs,
      long votePeriodMs,
      long diffusionPeriodMs,
      long committeeSize,
      long quorumNum,
      long quorumDen,
      long maxEndorserBlockReferencesSize,
      long maxEndorserBlockTxsSize,
      long sizeRb,
      long slotLengthMs) {
    if (slotLengthMs <= 0) {
      // Upstream refuses rather than dividing by it ("minCertificationGap: zero slot length").
      throw new IllegalArgumentException(
          "the genesis slot length must be positive to convert the Leios periods to slots, got "
              + slotLengthMs
              + " ms");
    }
    long totalMs =
        Math.addExact(
            Math.addExact(Math.multiplyExact(3L, announcementPeriodMs), votePeriodMs),
            diffusionPeriodMs);
    return new LeiosParams(
        ceilDiv(announcementPeriodMs, slotLengthMs),
        ceilDiv(votePeriodMs, slotLengthMs),
        ceilDiv(diffusionPeriodMs, slotLengthMs),
        sizeRb,
        maxEndorserBlockReferencesSize,
        maxEndorserBlockTxsSize,
        1,
        1,
        quorumNum,
        quorumDen,
        committeeSize,
        ceilDiv(totalMs, slotLengthMs),
        slotLengthMs);
  }

  /**
   * As {@link #fromDijkstraGenesis(long, long, long, long, long, long, long, long, long, long)},
   * for the Leios generation {@code generation}.
   *
   * <p>From {@link LeiosPrototype#W42} (rc-2026w41) a {@code maxEndorserBlockReferencesSize} above
   * {@code maxLeiosEbBytesSize} = {@value LeiosResourceLimits#W41_MAX_EB_BYTES} is refused: an EB
   * filled to it could not cross the LeiosFetch wire. Upstream fails hard where such a parameter is
   * first learned, at start-up or when an update is adopted ({@code guardLeiosWireLimit},
   * ouroboros-consensus {@code 5cc95f4c}, {@code
   * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:876-899};
   * {@code maxLeiosEbBytesSize}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestFetch.hs:200-218}); the value
   * itself is accepted. Earlier generations are not checked here.
   *
   * @throws IllegalArgumentException for a W41 parameter above the wire limit
   */
  public static LeiosParams fromDijkstraGenesis(
      LeiosPrototype generation,
      long announcementPeriodMs,
      long votePeriodMs,
      long diffusionPeriodMs,
      long committeeSize,
      long quorumNum,
      long quorumDen,
      long maxEndorserBlockReferencesSize,
      long maxEndorserBlockTxsSize,
      long sizeRb,
      long slotLengthMs) {
    if (generation.atLeast(LeiosPrototype.W42)
        && maxEndorserBlockReferencesSize > LeiosResourceLimits.W41_MAX_EB_BYTES) {
      throw new IllegalArgumentException(
          "maxEndorserBlockReferencesSize ("
              + maxEndorserBlockReferencesSize
              + ") exceeds the LeiosFetch message limit ("
              + LeiosResourceLimits.W41_MAX_EB_BYTES
              + "): under "
              + generation
              + " an endorser block filled to it could not cross the wire"
              + " (guardLeiosWireLimit) — refusing the parameter");
    }
    return fromDijkstraGenesis(
        announcementPeriodMs,
        votePeriodMs,
        diffusionPeriodMs,
        committeeSize,
        quorumNum,
        quorumDen,
        maxEndorserBlockReferencesSize,
        maxEndorserBlockTxsSize,
        sizeRb,
        slotLengthMs);
  }

  /** {@code (a + b - 1) / b} for non-negative {@code a} and positive {@code b}. */
  private static long ceilDiv(long milliseconds, long slotLengthMs) {
    if (milliseconds < 0) {
      throw new IllegalArgumentException("a Leios period must not be negative: " + milliseconds);
    }
    return Math.addExact(milliseconds, slotLengthMs - 1) / slotLengthMs;
  }

  /**
   * The forge-side minimum announcement→certification slot gap of {@code prototype-2026w35}: a
   * block may certify its parent's EB announcement only when {@code currentSlot − parentSlot > 10}
   * ({@code LeiosDemoTypes.hs minCertificationGap} — a compiled upstream constant there, not a
   * governance parameter, hence a constant here too). See {@code
   * lode/research/leios/respin-wire-2026-07.md} §"The certify rule".
   *
   * <p><b>Not a constant any more from {@code prototype-2026w36}</b>, where the same function
   * derives the gap from the three governed period lengths and the era's slot length — read {@link
   * #minCertificationGap()} on the params, not this field, on any path that can run under w36. This
   * field remains the w35 value and the default the ten-argument constructor fills in.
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

  // ---- The fixed vote window (rc-2026w43 mirror; owner decision 2026-10-26, Q3) ----------------

  /**
   * Upstream's equivocation wait, {@code lHdrWait = 3 s}. {@code LeiosVoting.hs} (ouroboros-
   * consensus {@code 7ff142d5}, and {@code 840e789b} for rc-2026w42) hard-codes it as a stub for
   * {@code 3·L_hdr} with a TODO to read the ledger, so it ignores the governed key 40.
   */
  public static final long UPSTREAM_L_HDR_WAIT_MS = 3000;

  /**
   * Upstream's vote window, {@code lVoteWindow = 4 s}, a stub for {@code L_vote} that ignores the
   * governed key 41 (the same file and TODO as {@link #UPSTREAM_L_HDR_WAIT_MS}).
   */
  public static final long UPSTREAM_L_VOTE_WINDOW_MS = 4000;

  /**
   * The slots from the announcement to the opening of the vote window the network actually uses:
   * upstream's 3 s over this net's slot length, rounded up. Equals {@link #equivocationWindow()}
   * while the governed L_hdr is the 1 s the stub assumes. On a net whose slot length does not
   * divide 3 s the rounding is bean's approximation: upstream compares wall-clock instants, bean
   * compares slots, so the window is up to one slot longer than upstream's there.
   */
  public long fixedVoteWaitSlots() {
    return ceilDiv(UPSTREAM_L_HDR_WAIT_MS, slotLengthMs);
  }

  /**
   * Upstream's 4 s vote window in slots, rounded up like {@link #fixedVoteWaitSlots()}; equals
   * {@link #lVote()} while key 41 is 4000 ms.
   */
  public long fixedVoteWindowSlots() {
    return ceilDiv(UPSTREAM_L_VOTE_WINDOW_MS, slotLengthMs);
  }

  /** The earliest slot at which voting may begin under the fixed window. */
  public long fixedVotingOpensAt(long announceSlot) {
    return announceSlot + fixedVoteWaitSlots();
  }

  /** Whether voting is open at {@code now} under the fixed window. */
  public boolean fixedVotingOpen(long announceSlot, long now) {
    return now >= fixedVotingOpensAt(announceSlot);
  }

  /**
   * The deadline slot of the fixed window: {@code announceSlot + 3 s + 4 s} in slots. Bean's window
   * includes this slot ({@link #withinFixedVoteWindow}); upstream's {@code now > deadline} compares
   * wall-clock instants, so it is already past the instant at the start of this slot (queue item
   * E1, reported and not changed here).
   */
  public long fixedVoteDeadlineSlot(long announceSlot) {
    return fixedVotingOpensAt(announceSlot) + fixedVoteWindowSlots();
  }

  /**
   * Whether {@code now} is inside the fixed window, both ends inclusive (as {@link
   * #withinVoteWindow}).
   */
  public boolean withinFixedVoteWindow(long announceSlot, long now) {
    return fixedVotingOpen(announceSlot, now) && now <= fixedVoteDeadlineSlot(announceSlot);
  }

  /**
   * Whether the window the governed parameters (keys 40 and 41) imply differs from the fixed one
   * bean votes by: the opening slot or the deadline slot is not the same. False on the live
   * parameters (1000 ms and 4000 ms).
   */
  public boolean voteWindowParamDiffers() {
    return equivocationWindow() != fixedVoteWaitSlots() || lVote != fixedVoteWindowSlots();
  }

  /**
   * Whether {@code now} lies inside the vote window {@code [announceSlot + 3·L_hdr, announceSlot +
   * 3·L_hdr + L_vote]} (both ends inclusive) for an EB announced at {@code announceSlot}. This is
   * the window the GOVERNED parameters imply; the node votes by the fixed one ({@link
   * #withinFixedVoteWindow}), which mirrors upstream.
   */
  public boolean withinVoteWindow(long announceSlot, long now) {
    return votingOpen(announceSlot, now) && now <= voteDeadlineSlot(announceSlot);
  }

  /**
   * The EB transaction-reservation TTL in slots, counted from the announcing RB: {@code
   * 3·L_hdr+L_vote+L_diff} (the sum of the per-period slot counts).
   *
   * <p>This is NOT a protocol deadline. Upstream places no upper bound on when a certificate may
   * land: {@code decideLeiosCertify} (ouroboros-consensus-diffusion {@code NodeKernel/Forge.hs})
   * only refuses to certify while {@code currentSlot - announceSlot <= minCertificationGap}, a
   * LOWER bound, and certification is otherwise limited to the RB directly after the announcing RB
   * (linear Leios). bean uses this sum only to bound how long an announced EB's transactions stay
   * reserved from later RB bodies and EBs (see {@code LeiosProducerNotifier}). The lower bound bean
   * enforces is {@link #minCertificationGap()}, derived differently (from the total in
   * milliseconds).
   */
  public long reservationTtl() {
    return equivocationWindow() + lVote + lDiff;
  }

  /**
   * The last slot at which an EB announced at {@code announceSlot} keeps its transactions reserved:
   * {@code announceSlot + }{@link #reservationTtl()}. Not a certificate deadline — see {@link
   * #reservationTtl()}.
   */
  public long reservationExpirySlot(long announceSlot) {
    return announceSlot + reservationTtl();
  }

  /**
   * Whether an EB announced at {@code announceSlot} still holds its reservation at {@code now}
   * (inclusive). Not a certificate deadline — see {@link #reservationTtl()}.
   */
  public boolean withinReservation(long announceSlot, long now) {
    return now <= reservationExpirySlot(announceSlot);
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
