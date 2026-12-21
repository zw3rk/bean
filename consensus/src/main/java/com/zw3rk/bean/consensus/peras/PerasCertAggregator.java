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
import java.util.Arrays;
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

  // L-2: Origin first, then UNSIGNED slot order (slots are Word64 words: a signed
  // ordering would sort slots >= 2^63 ahead of Origin), then unsigned hash bytes.
  private static final Comparator<PerasBoostedBlock> CANDIDATE_ORDER =
      (a, b) -> {
        int byOrigin = Boolean.compare(!a.isOrigin(), !b.isOrigin());
        if (byOrigin != 0) {
          return byOrigin;
        }
        if (a.isOrigin()) {
          return 0;
        }
        var pa = a.point().orElseThrow();
        var pb = b.point().orElseThrow();
        int bySlot = Long.compareUnsigned(pa.slot(), pb.slot());
        if (bySlot != 0) {
          return bySlot;
        }
        return Arrays.compareUnsigned(pa.hash(), pb.hash());
      };

  private final PerasParams params;
  private final PerasVoteStore voteStore;
  private final PerasCertStore certStore;
  private final PerasEpochContextResolver resolver;
  private final PerasMetrics metrics;
  private final LongSupplier arrivalNanos;
  private final Runnable onCertCreated;

  // C-4: no System::nanoTime default constructor exists: arrival time MUST be the
  // chain-relative RelativeTime supplier the composition root wires (a JVM-local clock
  // would be meaningless after a restart, PerasCertStore's documented invariant).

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

    // C-1: ONE atomic snapshot — votes plus the EXACT equivocated-seat set for this round.
    // The bounded diagnostic ring voteStore.equivocations() evicts old entries (256 across
    // all rounds) while the seat remains excluded in the exact set; reading it here let
    // evicted equivocators buy quorum.
    PerasVoteStore.RoundSnapshot snapshot = voteStore.roundSnapshot(roundNo);
    List<PerasVote> votes = snapshot.votes();
    if (votes.isEmpty()) {
      return new Outcome(Status.NO_VOTES, Optional.empty(), PerasRational.ZERO, required, 0, "");
    }
    // Equivocating seats earn nothing either way: excluded from every candidate's tally.
    Set<Integer> equivocatedSeats = snapshot.equivocatedSeats();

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
      // H-4: ascending seat order + first-seat-per-BLS-key wins. Two pools may register one
      // BLS key (valid distinct PoPs); PerasCertVerifier rejects duplicate voter keys, so
      // counting both seats would SELF_CHECK-fail forever even with honest quorum elsewhere.
      List<PerasVote> candidateVotes = new ArrayList<>(byCandidate.get(candidate));
      candidateVotes.sort(Comparator.comparingInt(PerasVote::seatIndex));
      Set<String> seenPublicKeys = new HashSet<>();
      for (PerasVote vote : candidateVotes) {
        if (equivocatedSeats.contains(vote.seatIndex()) || validBySeat.containsKey(vote.seatIndex())) {
          continue;
        }
        PerasVoteVerifier.VoteResult result = PerasVoteVerifier.verify(context, vote);
        if (!result.valid()) {
          continue;
        }
        String publicKeyHex =
            committee
                .seat(vote.seatIndex())
                .map(seat -> java.util.HexFormat.of().formatHex(seat.blsPublicKey()))
                .orElse("");
        if (!seenPublicKeys.add(publicKeyHex)) {
          continue; // later seat sharing this BLS key: counts zero, never forged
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
      PerasCertVerifier.CertResult check = new PerasCertVerifier(params).verify(context, cert);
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
      // cert now in the store rather than ours. L-2: a newly recorded duplicate winner is a
      // MultipleWinnersInRound alert — count it exactly once here.
      if (added.newlyRecorded()) {
        metrics.duplicateWinnerAlert();
      }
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
