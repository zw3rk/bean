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
import java.util.Set;

/**
 * Pure Peras certificate-inclusion rules, ported faithfully from upstream {@code
 * Ouroboros.Consensus.Peras.Cert.Inclusion} (verified against the upstream model-conformance test
 * {@code Test/Consensus/Peras/Cert/Inclusion.hs}): include the latest cert seen in a forged block
 * iff all three hold —
 *
 * <ol>
 *   <li><b>{@code noCertsFromTwoRoundsAgo}</b>: in rounds 0/1 this is <em>false</em> (vacuous —
 *       a cert from two rounds ago cannot exist, so inclusion never fires); from round 2 it holds
 *       iff the cert DB holds no cert for {@code currRound - 2}. In steady operation a cert for
 *       {@code currRound - 2} exists, so forged blocks carry no cert; inclusion is how a chain
 *       entering/exiting cooldown gets the latest cert on chain.</li>
 *   <li><b>Not expired</b>: {@code currRound <= A + latestCertRound} ({@code A} =
 *       {@code certMaxRounds}).</li>
 *   <li><b>Newer than on-chain</b>: latest seen is strictly newer than the latest on-chain cert
 *       round (vacuously true when nothing is on chain) — an already-on-chain cert is never
 *       re-included.</li>
 * </ol>
 *
 * <p>Pure and deterministic; the caller supplies a consistent snapshot ({@code certIds} from the
 * same instant as the other inputs, mirroring upstream's STM-transaction note).
 */
public final class PerasCertInclusion {

  private PerasCertInclusion() {}

  /** Evidence rules, mirroring upstream {@code PerasCertInclusionRule} constructors. */
  public sealed interface InclusionRule {
    /** @param currRoundNo current round (upstream explanation prints currRound-2, or N/A if < 2) */
    record NoCertsFromTwoRoundsAgo(PerasRoundNo currRoundNo) implements InclusionRule {}

    record LatestCertSeenIsNotExpired(PerasRoundNo latestCertSeenRound) implements InclusionRule {}

    record LatestCertSeenIsNewerThanLatestCertOnChain(
        PerasRoundNo latestCertSeenRound, Optional<PerasRoundNo> latestCertOnChainRound)
        implements InclusionRule {}
  }

  /** The typed decision, carrying the component outcomes either way. */
  public sealed interface InclusionDecision {
    boolean shouldInclude();

    /** Component outcomes in upstream conjunction order. */
    List<InclusionRule> satisfiedRules();

    List<InclusionRule> failedRules();

    record IncludeCert(
        PerasCert cert,
        PerasRoundNo currRoundNo,
        List<InclusionRule> satisfiedRules,
        List<InclusionRule> failedRules)
        implements InclusionDecision {
      public IncludeCert {
        Objects.requireNonNull(cert, "cert");
        Objects.requireNonNull(currRoundNo, "currRoundNo");
        satisfiedRules = List.copyOf(Objects.requireNonNull(satisfiedRules, "satisfiedRules"));
        failedRules = List.copyOf(Objects.requireNonNull(failedRules, "failedRules"));
        if (!failedRules.isEmpty()) {
          throw new IllegalArgumentException("IncludeCert must not carry failed rules");
        }
      }

      @Override
      public boolean shouldInclude() {
        return true;
      }
    }

    record DoNotIncludeCert(
        String reason,
        List<InclusionRule> satisfiedRules,
        List<InclusionRule> failedRules)
        implements InclusionDecision {
      public DoNotIncludeCert {
        Objects.requireNonNull(reason, "reason");
        satisfiedRules = List.copyOf(Objects.requireNonNull(satisfiedRules, "satisfiedRules"));
        failedRules = List.copyOf(Objects.requireNonNull(failedRules, "failedRules"));
      }

      @Override
      public boolean shouldInclude() {
        return false;
      }
    }
  }

  /**
   * The pure inclusion view (upstream {@code PerasCertInclusionView}).
   *
   * @param params protocol parameters (only {@code certMaxRounds} A is read)
   * @param currRoundNo current round
   * @param latestCertSeen latest cert seen by this node
   * @param latestCertOnChainRound latest on-chain cert round, empty = {@code Origin}
   * @param certIds rounds present in the cert DB snapshot
   */
  public record View(
      PerasParams params,
      PerasRoundNo currRoundNo,
      PerasCert latestCertSeen,
      Optional<PerasRoundNo> latestCertOnChainRound,
      Set<PerasRoundNo> certIds) {
    public View {
      Objects.requireNonNull(params, "params");
      Objects.requireNonNull(currRoundNo, "currRoundNo");
      Objects.requireNonNull(latestCertSeen, "latestCertSeen");
      Objects.requireNonNull(latestCertOnChainRound, "latestCertOnChainRound");
      certIds = Set.copyOf(Objects.requireNonNull(certIds, "certIds"));
    }
  }

  private static BigInteger unsigned(long v) {
    return new BigInteger(1, java.nio.ByteBuffer.allocate(8).putLong(v).array());
  }

  /** {@code noCertsFromTwoRoundsAgo}: false in rounds 0/1; else no cert for {@code curr-2} held. */
  public static boolean noCertsFromTwoRoundsAgo(View view) {
    Objects.requireNonNull(view, "view");
    if (Long.compareUnsigned(view.currRoundNo().value(), 2L) < 0) {
      return false;
    }
    // curr >= 2 in unsigned terms, so curr-2 cannot underflow here.
    PerasRoundNo twoAgo = new PerasRoundNo(view.currRoundNo().value() - 2L);
    return !view.certIds().contains(twoAgo);
  }

  /** Latest seen not expired: {@code currRound <= A + latestCertRound}. */
  public static boolean latestCertSeenIsNotExpired(View view) {
    Objects.requireNonNull(view, "view");
    BigInteger deadline =
        unsigned(view.params().certMaxRounds())
            .add(unsigned(view.latestCertSeen().roundNo().value()));
    return unsigned(view.currRoundNo().value()).compareTo(deadline) <= 0;
  }

  /** Latest seen strictly newer than latest on-chain (true when nothing is on chain). */
  public static boolean latestCertSeenIsNewerThanLatestCertOnChain(View view) {
    Objects.requireNonNull(view, "view");
    if (view.latestCertOnChainRound().isEmpty()) {
      return true;
    }
    return view
        .latestCertSeen()
        .roundNo()
        .compareTo(view.latestCertOnChainRound().get())
        > 0;
  }

  /** Evaluate {@code needCert}: include iff all three component rules hold. */
  public static InclusionDecision needCert(View view) {
    Objects.requireNonNull(view, "view");
    boolean noTwoAgo = noCertsFromTwoRoundsAgo(view);
    boolean notExpired = latestCertSeenIsNotExpired(view);
    boolean newer = latestCertSeenIsNewerThanLatestCertOnChain(view);

    InclusionRule r1 = new InclusionRule.NoCertsFromTwoRoundsAgo(view.currRoundNo());
    InclusionRule r2 =
        new InclusionRule.LatestCertSeenIsNotExpired(view.latestCertSeen().roundNo());
    InclusionRule r3 =
        new InclusionRule.LatestCertSeenIsNewerThanLatestCertOnChain(
            view.latestCertSeen().roundNo(), view.latestCertOnChainRound());

    List<InclusionRule> satisfied = new ArrayList<>(3);
    List<InclusionRule> failed = new ArrayList<>(3);
    (noTwoAgo ? satisfied : failed).add(r1);
    (notExpired ? satisfied : failed).add(r2);
    (newer ? satisfied : failed).add(r3);

    if (noTwoAgo && notExpired && newer) {
      return new InclusionDecision.IncludeCert(
          view.latestCertSeen(), view.currRoundNo(), satisfied, failed);
    }
    String reason =
        "cert inclusion withheld (noCertsFromTwoRoundsAgo=" + noTwoAgo
            + ", notExpired=" + notExpired + ", newerThanOnChain=" + newer + ")";
    return new InclusionDecision.DoNotIncludeCert(reason, satisfied, failed);
  }
}
