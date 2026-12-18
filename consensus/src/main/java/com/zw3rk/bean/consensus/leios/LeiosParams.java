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
 *       diffusion periods as whole SLOT COUNTS, each rounded up. Bean-internal only: upstream has
 *       no per-period slot count. They feed the EB transaction-reservation TTL ({@link
 *       #reservationTtl()}) and operator text; no protocol window is read from them.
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
 *   <li>{@code announcementPeriodMs} / {@code votePeriodMs} / {@code diffusionPeriodMs} — the
 *       governed update keys 40, 41 and 42 as enacted, in milliseconds: the values upstream holds
 *       ({@code Milliseconds32}, {@code llvAnnouncementPeriod}/{@code llvVotePeriod}/{@code
 *       llvDiffusionPeriod}, ouroboros-consensus {@code e77b540d0} {@code
 *       Ouroboros/Consensus/Leios/Protocol.hs:134-138}) and applies as wall-clock durations, never
 *       rounded. The vote window is read from these ({@link #voteTiming()}, {@link
 *       #voteUntilOffsetMs()}), never from the rounded slot counts, so a period that is not a whole
 *       number of slots (key 41 = 3800 ms, or 999 ms / 9999 ms) keeps its exact instants.
 * </ul>
 *
 * <p>Upstream converts milliseconds to slots in exactly one place, {@code minCertificationSlot}
 * (one ceiling over the TOTAL, see {@link #fromDijkstraGenesis}); bean's {@link
 * #minCertificationGap} is that ceiling. The quorum threshold {@code τ} is the exact reduced
 * rational of the genesis decimal or the enacted {@code UnitInterval} ({@code 0.99 → 99/100}).
 * Fidelity regression: {@code DijkstraGenesisLeiosFidelityTest} (node-app).
 *
 * <p>The vote window is measured in wall-clock milliseconds from the onset of the slot that
 * announced an EB ({@link LeiosVoteTiming}): voting may not begin until the {@code 3·L_hdr}
 * equivocation wait elapses. {@code 3·L_hdr + L_vote + L_diff} is the EB transaction-reservation
 * TTL ({@link #reservationTtl()}), not a certificate deadline: upstream bounds certification only
 * from below ({@link #minCertificationGap}). See {@code lode/research/leios/cip-0164.md} §6.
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
    long enactedSizeEb,
    long announcementPeriodMs,
    long votePeriodMs,
    long diffusionPeriodMs) {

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
    if (announcementPeriodMs < 0 || votePeriodMs < 0 || diffusionPeriodMs < 0) {
      throw new IllegalArgumentException(
          "a Leios period must not be negative: announcement="
              + announcementPeriodMs
              + " ms, vote="
              + votePeriodMs
              + " ms, diffusion="
              + diffusionPeriodMs
              + " ms");
    }
  }

  /**
   * As the canonical constructor, with the diffusion period in milliseconds taken as {@code lDiff ·
   * slotLengthMs}: the shape of callers that state keys 40 and 41 exactly but the diffusion period
   * in slots. Parameters read from a genesis or an enacted update never take this path ({@link
   * #fromDijkstraGenesis} keeps key 42 exact).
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
      long slotLengthMs,
      long enactedSizeEb,
      long announcementPeriodMs,
      long votePeriodMs) {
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
        enactedSizeEb,
        announcementPeriodMs,
        votePeriodMs,
        Math.multiplyExact(lDiff, slotLengthMs));
  }

  /**
   * As the canonical constructor, with the three governed periods in milliseconds taken as the slot
   * counts times the slot length ({@code lHdr · slotLengthMs}, {@code lVote · slotLengthMs}, {@code
   * lDiff · slotLengthMs}): the shape of parameters stated in slots, for which the slot window and
   * the millisecond window are the same.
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
      long slotLengthMs,
      long enactedSizeEb) {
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
        enactedSizeEb,
        Math.multiplyExact(lHdr, slotLengthMs),
        Math.multiplyExact(lVote, slotLengthMs),
        Math.multiplyExact(lDiff, slotLengthMs));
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
        enactedSizeEb,
        announcementPeriodMs,
        votePeriodMs,
        diffusionPeriodMs);
  }

  /**
   * The same parameters with the committee bound {@code committeeSize}: the seating rule seats
   * epoch {@code e} by the size captured in {@code e - 1} while every other value is the one in
   * force. Keeps all three periods exact (rebuilding from the slot counts would round them).
   */
  public LeiosParams withCommitteeSize(long committeeSize) {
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
        enactedSizeEb,
        announcementPeriodMs,
        votePeriodMs,
        diffusionPeriodMs);
  }

  /** The slot length the Leios nets run at (1 s) when a caller does not state one. */
  public static final long DEFAULT_SLOT_LENGTH_MS = 1000;

  /**
   * As the canonical constructor, with the default slot length ({@value #DEFAULT_SLOT_LENGTH_MS}
   * ms). The slot length converts the millisecond vote window to slots ({@link #voteDeadlineSlot}).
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
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:345-347}; {@code df9c58053}, the pin
   * of cardano-node {@code 11.3.0.164}, {@code PParams.hs:239-250}) while {@code lHdr}/{@code
   * lVote}/{@code lDiff} and {@code minCertificationGap} are SLOT COUNTS. Reading a millisecond
   * figure as a slot count would open the vote window thousands of slots late and certify nothing,
   * so the conversion happens exactly here, once, against the network's own slot length.
   *
   * <p>The three periods are kept exactly, in milliseconds ({@link #announcementPeriodMs}, {@link
   * #votePeriodMs}, {@link #diffusionPeriodMs}); every window is read from those. The slot counts
   * {@link #lHdr}/{@link #lVote}/{@link #lDiff} each round UP (a partially elapsed slot has not
   * elapsed) and are bean-internal. The certification gap is a single ceiling over the TOTAL, not
   * the sum of the rounded parts. At the rev cardano-node {@code 11.3.0.164} pins
   * (ouroboros-consensus {@code e77b540d075d2876ab73eabf35e51c44f4f221b6}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:593-610}) it is
   *
   * <pre>{@code
   * minCertificationSlot slotLength announcement vote diffusion announcingSlot =
   *   announcingSlot + SlotNo (fromIntegral ((totalMs + slotMs - 1) `div` slotMs))
   *  where totalMs = 3 * ms announcement + ms vote + ms diffusion
   * }</pre>
   *
   * and the header check refuses a certifying block before it ({@code TooYoung}, {@code
   * ouroboros-consensus-protocol/.../Protocol/PolyPraos.hs:923-935}). Genesis {@code 999 / 9999 /
   * 7000} ms at 1000 ms slots: {@code ⌈19996 / 1000⌉ = 20}. Earlier pins stated the same formula as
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
        slotLengthMs,
        maxEndorserBlockReferencesSize,
        announcementPeriodMs,
        votePeriodMs,
        diffusionPeriodMs);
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

  /**
   * The equivocation-detection window in slots, {@code 3·L_hdr} with {@code L_hdr} rounded up per
   * period. Feeds the reservation TTL ({@link #reservationTtl()}); the vote window is {@link
   * #voteTiming()}, in milliseconds.
   */
  public long equivocationWindow() {
    return 3 * lHdr;
  }

  /**
   * The vote timing these parameters set ({@code LeiosDemoTypes.hs leiosVoteTiming}): the window
   * opens {@code 3 ·} key 40 after the announcing slot's onset and closes key 41 later, both in
   * milliseconds and compared as wall-clock instants ({@link LeiosVoteTiming}). On the live
   * parameters (1000 ms, 4000 ms) that is {@code [onset + 3 s, onset + 7 s]}.
   */
  public LeiosVoteTiming voteTiming() {
    return LeiosVoteTiming.ofPeriods(announcementPeriodMs, votePeriodMs);
  }

  /**
   * Upstream's {@code voteUntil} as an offset from the announcing slot's onset, in milliseconds:
   * {@code 3·key40 + key41 + key42}, exact. The cast window of {@link #voteTiming()} closes at
   * {@code 3·key40 + key41}; a vote stays worth relaying and counting until this later instant, and
   * one received after it is {@code ArrivedTooLate} ({@code leiosVoteWindow}, ouroboros-consensus
   * {@code e77b540d0} {@code Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:438-448};
   * {@code Leios/VoteState.hs:248}). Its slot ceiling is {@link #minCertificationGap()} for
   * genesis-derived parameters: the earliest certifying block is the first slot at or after it.
   */
  public long voteUntilOffsetMs() {
    return Math.addExact(
        Math.addExact(Math.multiplyExact(3L, announcementPeriodMs), votePeriodMs),
        diffusionPeriodMs);
  }

  /**
   * The first slot whose onset is inside the vote window for an EB announced at {@code
   * announceSlot}: {@code announceSlot + ⌈3·key40 / slotLength⌉} ({@link
   * LeiosVoteTiming#firstOpenSlot}). A slot-granular view of {@link #voteTiming()}.
   */
  public long votingOpensAt(long announceSlot) {
    return voteTiming().firstOpenSlot(announceSlot, slotLengthMs);
  }

  /**
   * Whether voting is open at the onset of slot {@code now} for an EB announced at {@code
   * announceSlot}.
   */
  public boolean votingOpen(long announceSlot, long now) {
    return now >= votingOpensAt(announceSlot);
  }

  /**
   * The LAST slot whose onset is not past the vote deadline for an EB announced at {@code
   * announceSlot}: {@code announceSlot + ⌊(3·key40 + key41) / slotLength⌋} ({@link
   * LeiosVoteTiming#deadlineSlot}). Upstream's {@code TooLate} is {@code now > deadline} on the
   * instant ({@code LeiosVoting.hs:321, :377}), so a slot {@code s} is wholly past the deadline
   * exactly when {@code s > voteDeadlineSlot}. On the live net (1000/4000 ms, 1 s slots) the window
   * is {@code [announce+3, announce+7]} in slots, with the deadline AT the onset of {@code
   * announce+7}; with key 41 = 3800 ms it is {@code announce+6}.
   */
  public long voteDeadlineSlot(long announceSlot) {
    return voteTiming().deadlineSlot(announceSlot, slotLengthMs);
  }

  /**
   * Whether a decision taken at the onset of slot {@code now} is inside the vote window ({@link
   * LeiosVoteTiming#withinAtSlotOnset}). The node's cast gate compares wall-clock instants where a
   * clock is wired; this is the slot-onset form of the same rule.
   */
  public boolean withinVoteWindow(long announceSlot, long now) {
    return voteTiming().withinAtSlotOnset(announceSlot, now, slotLengthMs);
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
