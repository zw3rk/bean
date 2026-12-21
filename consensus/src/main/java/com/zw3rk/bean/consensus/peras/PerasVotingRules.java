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
package com.zw3rk.bean.consensus.peras;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure Peras voting rules VR-1A/VR-1B/VR-2A/VR-2B, ported faithfully from upstream {@code
 * Ouroboros.Consensus.Peras.Voting.Rules} (verbatim CIP-0140 logic; verified against the upstream
 * model-conformance test {@code Test/Consensus/Peras/Voting/Rules.hs}):
 *
 * <ul>
 *   <li><b>VR-1A</b> — the latest cert seen is from the previous round ({@code currRound ==
 *       certRound + 1}; {@code Origin} seen requires {@code currRound == 0}) <em>and</em> it
 *       arrived within {@code X} slots of its round start ({@code arrivalSlot <=
 *       roundStartSlot + X}; vacuous for {@code Origin}).</li>
 *   <li><b>VR-1B</b> — the candidate block extends the block boosted by the latest cert seen
 *       (vacuous for {@code Origin}). Callers compute {@code candidateBlockExtendsCert} on chain;
 *       for settled slots that MUST use {@link PerasCertStore#hasCertOnChain} (the corrected
 *       {@code immutableContainsHash} check), never a bare {@code cert.slot < immTipSlot}
 *       fallthrough.</li>
 *   <li><b>VR-2A</b> — the latest cert seen is at least {@code R} rounds old ({@code certRound +
 *       R <= currRound}; {@code Origin} seen requires {@code R <= currRound}).</li>
 *   <li><b>VR-2B</b> — the latest cert on chain is exactly {@code c*K} rounds ago for some {@code
 *       c >= 1}: {@code currRound > certRound} and {@code currRound mod K == certRound mod K}.
 *       With no cert on chain ({@code Origin}, treated as round {@code -1}) the check is {@code
 *       currRound mod K == K - 1}, so first recovery fires at round {@code K - 1}, additionally
 *       gated by the {@link PerasBootstrapPolicy} seam.</li>
 * </ul>
 *
 * <p>Voting is allowed iff {@code (VR-1A && VR-1B) || (VR-2A && VR-2B)}. The candidate block
 * itself is selected by the caller at the horizon {@link #candidateSlotHorizon(long, PerasParams)}
 * (preferred-chain tip before the slot at least {@code L} slots before the current round start —
 * upstream {@code perasChainAtCandidateBlock} in {@code Voting/View.hs}); this class only decides
 * whether voting for that candidate is allowed. All round/slot arithmetic is unsigned Word64.
 *
 * <p>Pure and deterministic: no I/O, no clock, no locks. {@code K == 0} makes VR-2B false rather
 * than dividing by zero.
 */
public final class PerasVotingRules {

  private PerasVotingRules() {}

  /** The latest cert seen, with the slot provenance VR-1A/VR-1B need. */
  public record LatestCertSeen(
      PerasCert cert, long arrivalSlot, long roundStartSlot, boolean candidateBlockExtendsCert) {
    public LatestCertSeen {
      Objects.requireNonNull(cert, "cert");
    }

    public PerasRoundNo certRound() {
      return cert.roundNo();
    }
  }

  /**
   * The pure voting view (upstream {@code PerasVotingView}).
   *
   * @param params protocol parameters (only R/K/X are read here)
   * @param currRoundNo current round
   * @param latestCertSeen latest cert seen, empty = {@code Origin} (never seen one)
   * @param latestCertOnChainRound latest on-chain cert round, empty = {@code Origin}
   * @param candidateBlock block being voted for (returned verbatim on a Vote decision)
   */
  public record View(
      PerasParams params,
      PerasRoundNo currRoundNo,
      Optional<LatestCertSeen> latestCertSeen,
      Optional<PerasRoundNo> latestCertOnChainRound,
      PerasBoostedBlock candidateBlock) {
    public View {
      Objects.requireNonNull(params, "params");
      Objects.requireNonNull(currRoundNo, "currRoundNo");
      Objects.requireNonNull(latestCertSeen, "latestCertSeen");
      Objects.requireNonNull(latestCertOnChainRound, "latestCertOnChainRound");
      Objects.requireNonNull(candidateBlock, "candidateBlock");
    }
  }

  /** Evidence rules, mirroring upstream {@code PerasVotingRule} constructors. */
  public sealed interface VotingRule {
    record Vr1a() implements VotingRule {}

    record Vr1b() implements VotingRule {}

    record Vr2a() implements VotingRule {}

    /** @param c the existential quotient {@code currRound / K} (unsigned), as upstream computes it */
    record Vr2b(PerasRoundNo c) implements VotingRule {
      public Vr2b {
        Objects.requireNonNull(c, "c");
      }
    }
  }

  /** The typed decision: vote for the candidate, or do not vote with the failed evidence. */
  public sealed interface VotingDecision {
    boolean shouldVote();

    /**
     * Vote for {@code boostedBlock} in {@code roundNo}.
     *
     * @param satisfiedRules the rules that held (VR-1A+VR-1B or VR-2A+VR-2B(c))
     */
    record VoteFor(PerasRoundNo roundNo, PerasBoostedBlock boostedBlock, List<VotingRule> satisfiedRules)
        implements VotingDecision {
      public VoteFor {
        Objects.requireNonNull(roundNo, "roundNo");
        Objects.requireNonNull(boostedBlock, "boostedBlock");
        satisfiedRules = List.copyOf(Objects.requireNonNull(satisfiedRules, "satisfiedRules"));
        if (satisfiedRules.isEmpty()) {
          throw new IllegalArgumentException("VoteFor must carry at least one satisfied rule");
        }
      }

      /** Convenience for a single-rule vote. */
      public VoteFor(PerasRoundNo roundNo, PerasBoostedBlock boostedBlock, VotingRule rule) {
        this(roundNo, boostedBlock, List.of(Objects.requireNonNull(rule, "rule")));
      }

      /** The first (primary) satisfied rule. */
      public VotingRule rule() {
        return satisfiedRules.get(0);
      }

      @Override
      public boolean shouldVote() {
        return true;
      }
    }

    /** Do not vote; {@code failedRules} names every rule that did not hold. */
    record DoNotVote(String reason, List<VotingRule> failedRules) implements VotingDecision {
      public DoNotVote {
        Objects.requireNonNull(reason, "reason");
        failedRules = List.copyOf(Objects.requireNonNull(failedRules, "failedRules"));
      }

      @Override
      public boolean shouldVote() {
        return false;
      }
    }
  }

  private static BigInteger unsigned(long v) {
    return new BigInteger(1, java.nio.ByteBuffer.allocate(8).putLong(v).array());
  }

  private static boolean unsignedLe(long a, long b) {
    return Long.compareUnsigned(a, b) <= 0;
  }

  /**
   * Candidate horizon (upstream {@code perasChainAtCandidateBlock}): {@code max(0,
   * roundStartSlot - L)} in unsigned arithmetic — the last slot at least {@code L} old at round
   * start. Saturates at 0, never underflows.
   */
  public static long candidateSlotHorizon(long roundStartSlot, PerasParams params) {
    Objects.requireNonNull(params, "params");
    if (Long.compareUnsigned(roundStartSlot, params.blockMinSlots()) <= 0) {
      return 0L;
    }
    return roundStartSlot - params.blockMinSlots();
  }

  /**
   * VR-1A: previous-round cert seen in time (round-0 + Origin-seen also satisfies sub-rule 1).
   * The round-0/Origin sub-case is additionally gated by an explicit bootstrap round: when
   * {@code bootstrapRound > 0} is configured and {@code currRound < bootstrapRound} (unsigned),
   * VR-1A is false even at round 0 (OC PR #2444 consistency with VR-2B's bootstrap gate).
   */
  public static boolean vr1a(View view) {
    Objects.requireNonNull(view, "view");
    if (view.latestCertSeen().isEmpty()) {
      if (!view.currRoundNo().equals(PerasRoundNo.ZERO)) {
        return false;
      }
      return view.params().bootstrapRound().isEmpty()
          || Long.compareUnsigned(
                  view.currRoundNo().value(), view.params().bootstrapRound().getAsLong())
              >= 0;
    }
    LatestCertSeen seen = view.latestCertSeen().get();
    boolean previousRound =
        unsigned(view.currRoundNo().value())
            .equals(unsigned(seen.certRound().value()).add(BigInteger.ONE));
    boolean inTime =
        unsigned(seen.arrivalSlot())
                .compareTo(
                    unsigned(seen.roundStartSlot())
                        .add(unsigned(view.params().certArrivalThreshold())))
                <= 0;
    return previousRound && inTime;
  }

  /** VR-1B: candidate extends the latest seen cert's boosted block (vacuous for Origin seen). */
  public static boolean vr1b(View view) {
    Objects.requireNonNull(view, "view");
    return view.latestCertSeen().map(LatestCertSeen::candidateBlockExtendsCert).orElse(true);
  }

  /** VR-2A: last cert seen at least R rounds ago (Origin seen: R <= currRound). */
  public static boolean vr2a(View view) {
    Objects.requireNonNull(view, "view");
    if (view.latestCertSeen().isEmpty()) {
      return unsignedLe(view.params().ignoranceRounds(), view.currRoundNo().value());
    }
    BigInteger threshold =
        unsigned(view.latestCertSeen().get().certRound().value())
            .add(unsigned(view.params().ignoranceRounds()));
    return threshold.compareTo(unsigned(view.currRoundNo().value())) <= 0;
  }

  /** The VR-2B existential quotient {@code c = currRound / K} (unsigned; 0 when K == 0). */
  public static PerasRoundNo vr2bQuotient(View view) {
    Objects.requireNonNull(view, "view");
    long k = view.params().cooldownRounds();
    if (k == 0L) {
      return PerasRoundNo.ZERO;
    }
    return new PerasRoundNo(Long.divideUnsigned(view.currRoundNo().value(), k));
  }

  /** VR-2B under the params-derived bootstrap policy. */
  public static boolean vr2b(View view) {
    return vr2b(view, PerasBootstrapPolicy.fromParams(view.params()));
  }

  /**
   * VR-2B: on-chain cert exactly {@code c*K} rounds ago with {@code c >= 1} implied by {@code
   * currRound > certRound} plus congruence; {@code Origin} on chain requires {@code currRound mod
   * K == K - 1} (Origin as round -1) and the bootstrap policy's permission.
   */
  public static boolean vr2b(View view, PerasBootstrapPolicy bootstrapPolicy) {
    Objects.requireNonNull(view, "view");
    Objects.requireNonNull(bootstrapPolicy, "bootstrapPolicy");
    long k = view.params().cooldownRounds();
    if (k == 0L) {
      return false;
    }
    long curr = view.currRoundNo().value();
    if (view.latestCertOnChainRound().isEmpty()) {
      return Long.remainderUnsigned(curr, k) == k - 1
          && bootstrapPolicy.allowsBootstrapRecovery(view.currRoundNo(), view.params());
    }
    long cert = view.latestCertOnChainRound().get().value();
    return Long.compareUnsigned(curr, cert) > 0
        && Long.remainderUnsigned(curr, k) == Long.remainderUnsigned(cert, k);
  }

  /** VR-1 happy path: VR-1A && VR-1B. */
  public static boolean vr1(View view) {
    return vr1a(view) && vr1b(view);
  }

  /** VR-2 cooldown-exit path under the params-derived bootstrap policy: VR-2A && VR-2B. */
  public static boolean vr2(View view) {
    return vr2(view, PerasBootstrapPolicy.fromParams(view.params()));
  }

  /** VR-2 cooldown-exit path under an explicit bootstrap policy: VR-2A && VR-2B. */
  public static boolean vr2(View view, PerasBootstrapPolicy bootstrapPolicy) {
    return vr2b(view, bootstrapPolicy) && vr2a(view);
  }

  /** Evaluate the rules under the params-derived bootstrap policy (upstream model). */
  public static VotingDecision isPerasVotingAllowed(View view) {
    return isPerasVotingAllowed(view, PerasBootstrapPolicy.fromParams(view.params()));
  }

  /** Evaluate the rules: vote iff {@code (VR-1A && VR-1B) || (VR-2A && VR-2B)}. */
  public static VotingDecision isPerasVotingAllowed(
      View view, PerasBootstrapPolicy bootstrapPolicy) {
    Objects.requireNonNull(view, "view");
    boolean a1 = vr1a(view);
    boolean b1 = vr1b(view);
    boolean a2 = vr2a(view);
    boolean b2 = vr2b(view, bootstrapPolicy);
    if (a1 && b1) {
      return new VotingDecision.VoteFor(
          view.currRoundNo(), view.candidateBlock(),
          List.of(new VotingRule.Vr1a(), new VotingRule.Vr1b()));
    }
    if (a2 && b2) {
      return new VotingDecision.VoteFor(
          view.currRoundNo(), view.candidateBlock(),
          List.of(new VotingRule.Vr2a(), new VotingRule.Vr2b(vr2bQuotient(view))));
    }
    List<VotingRule> failed = new ArrayList<>(4);
    if (!a1) {
      failed.add(new VotingRule.Vr1a());
    }
    if (!b1) {
      failed.add(new VotingRule.Vr1b());
    }
    if (!a2) {
      failed.add(new VotingRule.Vr2a());
    }
    if (!b2) {
      failed.add(new VotingRule.Vr2b(vr2bQuotient(view)));
    }
    String reason =
        "no voting rule satisfied (VR-1A=" + a1 + ", VR-1B=" + b1 + ", VR-2A=" + a2
            + ", VR-2B=" + b2 + ")";
    return new VotingDecision.DoNotVote(reason, failed);
  }
}
