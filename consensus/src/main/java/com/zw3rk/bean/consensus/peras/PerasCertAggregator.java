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

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * The quorum certificate aggregator (Wave P5): when the votes in {@link PerasVoteStore} for one
 * boosted block reach the round's quorum ({@code tau + margin}, exact rational comparison),
 * forge the {@link PerasCert}, self-verify it through {@link PerasCertVerifier}
 * (defense-in-depth: an aggregator bug can never insert an unverifiable cert), and insert it
 * into {@link PerasCertStore} — which durably appends it, updates {@link PerasWeightSnapshot},
 * fires the snapshot-change callback (the {@code MultiPeerFollower} fingerprint wakeup), and
 * publishes it on the ObjectDiffusion cert ticket cursor.
 *
 * <p>Counting rules: each committee seat counts at most once; a seat with a recorded
 * equivocation in {@link PerasVoteStore} is excluded entirely (neither its first nor its
 * conflicting vote earns weight — an equivocator cannot buy quorum with either ballot); only
 * votes that verify against the round's epoch committee count, at their exact verifier weight.
 * Candidate blocks are tried in a deterministic order (slot, then hash), so every honest node
 * aggregating the same vote set forges the identical certificate.
 */
public final class PerasCertAggregator {

  /** The typed aggregation outcome. */
  public enum Status {
    /** Quorum reached; the forged cert was verified and inserted (or was already canonical). */
    CERT_CREATED,
    /** A canonical cert for this round is already in the cert store; nothing forged. */
    CERT_ALREADY_PRESENT,
    /** Votes exist but no candidate block reached quorum weight. */
    BELOW_QUORUM,
    /** No votes for this round are stored. */
    NO_VOTES,
    /** No epoch context resolves this round (drop/defer, never a crash). */
    NO_CONTEXT,
    /** Quorum weight was reached but the forged cert failed self-verification; not inserted. */
    SELF_CHECK_FAILED
  }

  /**
   * @param status the outcome
   * @param cert the canonical cert for the round, when present/created
   * @param weight exact counted weight of the best candidate ({@code ZERO} when none counted)
   * @param requiredQuorum {@code tau + margin} for the round's params ({@code ZERO} with no context)
   * @param countedSeats distinct valid seats counted toward {@code weight}
   * @param reason machine-stable detail (empty on success)
   */
  public record Outcome(
      Status status,
      Optional<PerasCert> cert,
      PerasRational weight,
      PerasRational requiredQuorum,
      int countedSeats,
      String reason) {
    public Outcome {
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(cert, "cert");
      Objects.requireNonNull(weight, "weight");
      Objects.requireNonNull(requiredQuorum, "requiredQuorum");
      Objects.requireNonNull(reason, "reason");
    }
  }

  private static final Comparator<PerasBoostedBlock> CANDIDATE_ORDER =
      Comparator.comparing(
              (PerasBoostedBlock b) ->
                  b.point().map(p -> java.math.BigInteger.valueOf(p.slot())).orElse(BigInteger.ZERO))
          .thenComparing(
              b ->
                  b.point()
                      .map(p -> java.util.HexFormat.of().formatHex(p.hash()))
                      .orElse(""));

  private final PerasParams params;
  private final PerasVoteStore voteStore;
  private final PerasCertStore certStore;
  private final PerasEpochContextResolver resolver;
  private final PerasMetrics metrics;
  private final LongSupplier arrivalNanos;
  private final Runnable onCertCreated;

  public PerasCertAggregator(
      PerasParams params,
      PerasVoteStore voteStore,
      PerasCertStore certStore,
      PerasEpochContextResolver resolver,
      PerasMetrics metrics) {
    this(params, voteStore, certStore, resolver, metrics, System::nanoTime, null);
  }

  public PerasCertAggregator(
      PerasParams params,
      PerasVoteStore voteStore,
      PerasCertStore certStore,
      PerasEpochContextResolver resolver,
      PerasMetrics metrics,
      LongSupplier arrivalNanos,
      Runnable onCertCreated) {
    this.params = Objects.requireNonNull(params, "params");
    this.voteStore = Objects.requireNonNull(voteStore, "voteStore");
    this.certStore = Objects.requireNonNull(certStore, "certStore");
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.arrivalNanos = Objects.requireNonNull(arrivalNanos, "arrivalNanos");
    this.onCertCreated = onCertCreated;
  }

  /** The exact quorum weight required ({@code tau + margin}) under this aggregator's params. */
  public PerasRational requiredQuorum() {
    return PerasCertVerifier.add(
        params.quorumWeightThreshold(), params.quorumWeightThresholdSafetyMargin());
  }

  /**
   * Try to aggregate a certificate for {@code roundNo} from the currently stored votes.
   * Lock-safe throughout: the vote-store snapshot and the resolver lookup happen with no store
   * lock held across verification, and the cert-store insert fires its wakeup callback outside
   * its own lock (inside {@link PerasCertStore#addCert}).
   *
   * @throws IOException when the cert-store durable append fails (in-memory state is then
   *     untouched by the store contract, and a later call retries cleanly)
   */
  public Outcome tryAggregate(PerasRoundNo roundNo) throws IOException {
    Objects.requireNonNull(roundNo, "roundNo");
    PerasRational required = requiredQuorum();

    Optional<PerasCertStore.StoredCert> existing = certStore.cert(roundNo);
    if (existing.isPresent()) {
      return new Outcome(
          Status.CERT_ALREADY_PRESENT,
          Optional.of(existing.get().cert()),
          required,
          required,
          existing.get().cert().voters().size(),
          "");
    }

    var resolved = resolver.resolve(roundNo);
    if (!(resolved instanceof PerasEpochContextResolver.ResolveResult.Found found)
        || !found.context().contains(roundNo)) {
      return new Outcome(Status.NO_CONTEXT, Optional.empty(), PerasRational.ZERO, required, 0,
          "no epoch context for round " + roundNo.unsignedValue());
    }
    PerasEpochContextResolver.BoundedContext context = found.context();
    PerasCommittee committee = context.committee();

    List<PerasVote> votes = voteStore.votesForRound(roundNo);
    if (votes.isEmpty()) {
      return new Outcome(Status.NO_VOTES, Optional.empty(), PerasRational.ZERO, required, 0, "");
    }

    // Equivocating seats earn nothing either way: excluded from every candidate's tally.
    Set<Integer> equivocatedSeats = new HashSet<>();
    for (PerasVoteStore.Equivocation equivocation : voteStore.equivocations()) {
      if (equivocation.roundNo().equals(roundNo)) {
        equivocatedSeats.add(equivocation.seatIndex());
      }
    }

    // Group by candidate block, then evaluate candidates in deterministic order.
    Map<PerasBoostedBlock, List<PerasVote>> byCandidate = new LinkedHashMap<>();
    for (PerasVote vote : votes) {
      byCandidate.computeIfAbsent(vote.boostedBlock(), k -> new ArrayList<>()).add(vote);
    }
    List<PerasBoostedBlock> candidates = new ArrayList<>(byCandidate.keySet());
    candidates.sort(CANDIDATE_ORDER);

    PerasRational bestWeight = PerasRational.ZERO;
    int bestSeats = 0;
    for (PerasBoostedBlock candidate : candidates) {
      // Each seat at most once (the store already keeps one vote per seat; this is belt-and-
      // braces against any future store change), equivocating seats excluded, invalid votes
      // earn zero.
      Map<Integer, PerasVote> validBySeat = new TreeMap<>();
      PerasRational weight = PerasRational.ZERO;
      for (PerasVote vote : byCandidate.get(candidate)) {
        if (equivocatedSeats.contains(vote.seatIndex()) || validBySeat.containsKey(vote.seatIndex())) {
          continue;
        }
        PerasVoteVerifier.VoteResult result = PerasVoteVerifier.verify(context, vote);
        if (!result.valid()) {
          continue;
        }
        validBySeat.put(vote.seatIndex(), vote);
        weight = PerasCertVerifier.add(weight, result.weight());
      }
      if (PerasCertVerifier.compare(weight, bestWeight) > 0) {
        bestWeight = weight;
        bestSeats = validBySeat.size();
      }
      if (validBySeat.isEmpty() || PerasCertVerifier.compare(weight, required) < 0) {
        continue;
      }

      // Quorum: forge (canonical voters bitmap + ordered non-persistent VRF outputs come from
      // PerasCertVoters via forgeCert), self-verify, then insert durably.
      PerasCert cert = PerasCertVerifier.forgeCert(new ArrayList<>(validBySeat.values()));
      PerasCertVerifier.CertResult check = new PerasCertVerifier(params).verify(committee, cert);
      if (!check.valid()) {
        return new Outcome(
            Status.SELF_CHECK_FAILED,
            Optional.empty(),
            weight,
            required,
            validBySeat.size(),
            "forged cert failed self-verification: " + check.reason());
      }
      PerasCertStore.AddOutcome added = certStore.addCert(cert, arrivalNanos.getAsLong());
      if (added.status() == PerasCertStore.AddOutcome.Status.ADDED) {
        metrics.certAdmitted();
        metrics.observeCertRound(roundNo);
        metrics.setWeightSnapshotFingerprint(certStore.weightSnapshot().fingerprint());
        if (onCertCreated != null) {
          onCertCreated.run();
        }
        return new Outcome(
            Status.CERT_CREATED, Optional.of(cert), weight, required, validBySeat.size(), "");
      }
      // A concurrent/duplicate insert won the round (or the round pruned): report the canonical
      // cert now in the store rather than ours.
      Optional<PerasCertStore.StoredCert> canonical = certStore.cert(roundNo);
      return new Outcome(
          Status.CERT_ALREADY_PRESENT,
          canonical.map(PerasCertStore.StoredCert::cert),
          weight,
          required,
          validBySeat.size(),
          "store status " + added.status());
    }

    return new Outcome(
        Status.BELOW_QUORUM,
        Optional.empty(),
        bestWeight,
        required,
        bestSeats,
        "counted weight below tau+margin (equivocating seats excluded: " + equivocatedSeats.size() + ")");
  }
}
