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
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The hardened pre-crypto admission pipeline for diffused Peras certs and votes (Wave P4),
 * enforcing the strict cheap-to-expensive DoS order audited for this wave (neon#xhigh §5.3):
 *
 * <ol>
 *   <li><b>Encoded-size cap</b> ({@value #CERT_MAX_ENCODED_BYTES} B cert / {@value
 *       #VOTE_MAX_ENCODED_BYTES} B vote single-object caps, M-7) checked before full decode on
 *       the {@code *Encoded} entry points;</li>
 *   <li><b>CBOR syntax &amp; canonical bitmap</b> — decode via {@link PerasCert#decode} /
 *       {@link PerasVote#decode}, whose bitmap reader rejects non-zero trailing bits;</li>
 *   <li><b>Round window &amp; future-slot bounds</b> (anti-{@code tweag#218}): {@code roundNo ∈
 *       [minAdmissibleRound, currentRound + 1]} and {@code boostedBlock.slot <=
 *       roundStartSlot(roundNo)} for non-Origin blocks, both before crypto. A round whose epoch
 *       context is not (yet) resolvable is <em>deferred</em> ({@link Outcome#DEFERRED_NO_CONTEXT}),
 *       never a crash — peer-triggered {@code EpochContextNotFoundForRound} cannot tear the
 *       session down;</li>
 *   <li><b>High-water / DB dedup before crypto</b>: identical duplicates and pruned-historical
 *       certs are refused without verification (no post-GC replay CPU). A <em>conflicting</em>
 *       cert for a live round still goes through crypto, so a {@code DUPLICATE_WINNER} alert is
 *       raised only for a cryptographically valid forgery-target — never for an unverified
 *       forged cert;</li>
 *   <li><b>Per-peer token bucket</b> ({@link PerasPeerRateLimiter}) bounds verification CPU per
 *       peer; rate-limited submissions cost zero crypto;</li>
 *   <li><b>Crypto verification</b> via {@link CertVerifierFn}/{@link VoteVerifierFn} (subgroup
 *       checks inside {@link PerasBls} precede every MSM/pairing) under the resolved epoch
 *       context — the resolver is lock-safe (CON4-3) and resolution never throws on peer data;</li>
 *   <li><b>Store insertion &amp; wakeup</b>: valid objects enter {@link PerasCertStore} /
 *       {@link PerasVoteStore}; a newly admitted cert fires {@code onCertAdmitted} (the
 *       out-of-band re-selection wakeup toward {@code PerasWeightSnapshot}/{@code
 *       MultiPeerFollower}) and a valid conflicting cert records a {@code DUPLICATE_WINNER}
 *       alert + metric and is quarantined — {@code MultipleWinnersInRound} never crashes the
 *       node.</li>
 * </ol>
 *
 * <p>Every refusal is a typed {@link Outcome} value (and a {@link PerasMetrics} increment),
 * never an exception on peer data. The verifier functions are injectable so tests can spy on
 * exactly when crypto would have run.
 */
public final class PerasObjectAdmission {

  /**
   * Encoded single-cert cap (M-7): one certificate object bounded at 20_000 B. The 220_000 B
   * upstream figure is the 10-cert batch ingress queue (10 × 20_000 + 10%), not a per-object cap.
   */
  public static final int CERT_MAX_ENCODED_BYTES = 20_000;

  /**
   * Encoded single-vote cap (M-7): one vote object bounded at 1_000 B. The 55_000 B figure is
   * the 50-vote batch ingress queue (50 × 1_000 + 10%).
   */
  public static final int VOTE_MAX_ENCODED_BYTES = 1_000;

  /** Typed pipeline outcome; peer floods are values, not exceptions. */
  public enum Outcome {
    ADMITTED_CERT,
    ADMITTED_VOTE,
    REJECTED_SIZE,
    REJECTED_SYNTAX,
    REJECTED_WINDOW,
    REJECTED_FUTURE_SLOT,
    REJECTED_DUPLICATE,
    REJECTED_PRUNED,
    REJECTED_RATE_LIMITED,
    /** In-window round with no resolvable epoch context yet: dropped/deferred, no crash. */
    DEFERRED_NO_CONTEXT,
    REJECTED_CRYPTO,
    REJECTED_STORE,
    /** A valid conflicting cert: alert recorded, canonical kept, round quarantined (no crash). */
    DUPLICATE_WINNER,
    /** A valid equivocating vote: recorded by the vote store, refused from quorum. */
    EQUIVOCATION_RECORDED
  }

  /** Certificate crypto verification against a resolved epoch context (false = invalid). */
  @FunctionalInterface
  public interface CertVerifierFn {
    boolean verify(PerasEpochContextResolver.BoundedContext context, PerasCert cert);
  }

  /** Vote crypto verification against a resolved epoch context (false = invalid). */
  @FunctionalInterface
  public interface VoteVerifierFn {
    boolean verify(PerasEpochContextResolver.BoundedContext context, PerasVote vote);
  }

  /** Production cert verifier: {@link PerasCertVerifier} under {@code params}. */
  public static CertVerifierFn certVerifier(PerasParams params) {
    PerasCertVerifier verifier = new PerasCertVerifier(params);
    return (context, cert) -> verifier.verify(context, cert).valid();
  }

  /** Production vote verifier: {@link PerasVoteVerifier}. */
  public static VoteVerifierFn voteVerifier() {
    return (context, vote) -> PerasVoteVerifier.verify(context, vote).valid();
  }

  private final PerasCertStore certStore; // nullable: certs then reject at the store stage
  private final PerasVoteStore voteStore; // nullable: votes then reject at the store stage
  private final PerasEpochContextResolver resolver;
  private final CertVerifierFn certVerifier;
  private final VoteVerifierFn voteVerifier;
  private final PerasMetrics metrics;
  private final Supplier<PerasRoundNo> currentRound;
  private final Supplier<PerasRoundNo> minAdmissibleRound;
  private final LongSupplier arrivalRelativeNanos;
  private final PerasPeerRateLimiter rateLimiter;
  private final Runnable onCertAdmitted;

  public PerasObjectAdmission(
      PerasCertStore certStore,
      PerasVoteStore voteStore,
      PerasEpochContextResolver resolver,
      CertVerifierFn certVerifier,
      VoteVerifierFn voteVerifier,
      PerasMetrics metrics,
      Supplier<PerasRoundNo> currentRound,
      Supplier<PerasRoundNo> minAdmissibleRound,
      LongSupplier arrivalRelativeNanos,
      PerasPeerRateLimiter rateLimiter,
      Runnable onCertAdmitted) {
    this.certStore = certStore;
    this.voteStore = voteStore;
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.certVerifier = Objects.requireNonNull(certVerifier, "certVerifier");
    this.voteVerifier = Objects.requireNonNull(voteVerifier, "voteVerifier");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.currentRound = Objects.requireNonNull(currentRound, "currentRound");
    this.minAdmissibleRound = Objects.requireNonNull(minAdmissibleRound, "minAdmissibleRound");
    this.arrivalRelativeNanos = Objects.requireNonNull(arrivalRelativeNanos, "arrivalRelativeNanos");
    this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
    this.onCertAdmitted = onCertAdmitted == null ? () -> {} : onCertAdmitted;
  }

  // ---- certificates ---------------------------------------------------------------------------------

  /**
   * Admit one encoded cert from {@code peer}: size cap before decode, then syntax, window,
   * future-slot, dedup, rate limit, crypto, store. Never throws on peer data.
   */
  public Outcome admitCertEncoded(String peer, byte[] encoded) {
    Objects.requireNonNull(encoded, "encoded");
    metrics.certReceived();
    if (encoded.length > CERT_MAX_ENCODED_BYTES) {
      return rejectCert(Outcome.REJECTED_SIZE, PerasMetrics.RejectReason.SIZE);
    }
    PerasCert cert;
    try {
      cert = PerasCert.decode(encoded);
    } catch (RuntimeException malformed) {
      return rejectCert(Outcome.REJECTED_SYNTAX, PerasMetrics.RejectReason.SYNTAX);
    }
    return admitCertPipeline(peer, cert, encoded.length);
  }

  /**
   * Admit one already-decoded cert (the ObjectDiffusion inbound path, where the typed codec has
   * decoded the object): the wire decoder already enforced the single-object cap on the raw
   * slice before allocating voters (M-7), so no throwaway re-encoding happens here — size 0
   * skips the re-check. Never throws on peer data.
   */
  public Outcome admitCert(String peer, PerasCert cert) {
    Objects.requireNonNull(cert, "cert");
    metrics.certReceived();
    return admitCertPipeline(peer, cert, 0);
  }

  private Outcome admitCertPipeline(String peer, PerasCert cert, int encodedSize) {
    if (encodedSize > CERT_MAX_ENCODED_BYTES) {
      return rejectCert(Outcome.REJECTED_SIZE, PerasMetrics.RejectReason.SIZE);
    }
    PerasRoundNo round = cert.roundNo();
    if (!inWindow(round)) {
      return rejectCert(Outcome.REJECTED_WINDOW, PerasMetrics.RejectReason.WINDOW);
    }
    Optional<PerasEpochContextResolver.BoundedContext> context = resolveContext(round);
    if (context.isEmpty()) {
      return rejectCert(Outcome.DEFERRED_NO_CONTEXT, PerasMetrics.RejectReason.NO_CONTEXT);
    }
    if (isFutureSlot(context.get(), round, cert.boostedBlock())) {
      return rejectCert(Outcome.REJECTED_FUTURE_SLOT, PerasMetrics.RejectReason.FUTURE_SLOT);
    }
    if (certStore == null) {
      return rejectCert(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
    }
    // Dedup BEFORE crypto (but a conflicting cert for a live round proceeds to crypto so only
    // cryptographically valid conflicts ever raise DUPLICATE_WINNER). M-2: a closed store is a
    // typed rejection here, never an escaped IllegalStateException.
    PerasCertStore.AddOutcome preview;
    try {
      preview = certStore.previewAddCert(cert);
    } catch (IllegalStateException storeClosed) {
      return rejectCert(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
    }
    switch (preview.status()) {
      case DUPLICATE_IDENTICAL -> {
        return rejectCert(Outcome.REJECTED_DUPLICATE, PerasMetrics.RejectReason.DUPLICATE);
      }
      case PRUNED_HISTORICAL -> {
        return rejectCert(Outcome.REJECTED_PRUNED, PerasMetrics.RejectReason.PRUNED);
      }
      case DUPLICATE_WINNER, ADDED -> {
        // proceed: ADDED is new; DUPLICATE_WINNER must prove itself cryptographically first
      }
    }
    if (!rateLimiter.tryAcquire(peer)) {
      return rejectCert(Outcome.REJECTED_RATE_LIMITED, PerasMetrics.RejectReason.RATE_LIMITED);
    }
    boolean valid;
    try {
      valid = certVerifier.verify(context.get(), cert);
    } catch (RuntimeException verifierFailure) {
      valid = false; // a verifier crash on peer data is a rejection, never a teardown
    }
    if (!valid) {
      return rejectCert(Outcome.REJECTED_CRYPTO, PerasMetrics.RejectReason.CRYPTO);
    }
    long duplicateAlertsBefore = certStore.duplicateWinnerCount();
    PerasCertStore.AddOutcome outcome;
    try {
      outcome = certStore.addCert(cert, arrivalRelativeNanos.getAsLong());
    } catch (IOException | RuntimeException storeFailure) {
      return rejectCert(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
    }
    return switch (outcome.status()) {
      case ADDED -> {
        metrics.certAdmitted();
        metrics.observeCertRound(round);
        metrics.setWeightSnapshotFingerprint(certStore.weightSnapshot().fingerprint());
        try {
          onCertAdmitted.run();
        } catch (RuntimeException callbackFailure) {
          // The wakeup is best-effort: a faulty listener must never undo a durable admission.
        }
        yield Outcome.ADMITTED_CERT;
      }
      case DUPLICATE_WINNER -> {
        // M-3: count only when the store actually recorded a NEW alert (a raced replay that
        // the store deduped must not inflate the metric past the store count).
        if (certStore.duplicateWinnerCount() > duplicateAlertsBefore) {
          metrics.duplicateWinnerAlert();
        }
        yield Outcome.DUPLICATE_WINNER;
      }
      case DUPLICATE_IDENTICAL ->
          rejectCert(Outcome.REJECTED_DUPLICATE, PerasMetrics.RejectReason.DUPLICATE);
      case PRUNED_HISTORICAL ->
          rejectCert(Outcome.REJECTED_PRUNED, PerasMetrics.RejectReason.PRUNED);
    };
  }

  // ---- votes ------------------------------------------------------------------------------------------

  /** Admit one encoded vote from {@code peer} (same stage order as certs). Never throws. */
  public Outcome admitVoteEncoded(String peer, byte[] encoded) {
    Objects.requireNonNull(encoded, "encoded");
    metrics.voteReceived();
    if (encoded.length > VOTE_MAX_ENCODED_BYTES) {
      return rejectVote(Outcome.REJECTED_SIZE, PerasMetrics.RejectReason.SIZE);
    }
    PerasVote vote;
    try {
      vote = PerasVote.decode(encoded);
    } catch (RuntimeException malformed) {
      return rejectVote(Outcome.REJECTED_SYNTAX, PerasMetrics.RejectReason.SYNTAX);
    }
    return admitVotePipeline(peer, vote, encoded.length);
  }

  /** Admit one already-decoded vote (the ObjectDiffusion inbound path; M-7: no re-encode, the
   * wire decoder enforced the single-object cap). Never throws. */
  public Outcome admitVote(String peer, PerasVote vote) {
    Objects.requireNonNull(vote, "vote");
    metrics.voteReceived();
    return admitVotePipeline(peer, vote, 0);
  }

  private Outcome admitVotePipeline(String peer, PerasVote vote, int encodedSize) {
    if (encodedSize > VOTE_MAX_ENCODED_BYTES) {
      return rejectVote(Outcome.REJECTED_SIZE, PerasMetrics.RejectReason.SIZE);
    }
    PerasRoundNo round = vote.roundNo();
    if (!inWindow(round)) {
      return rejectVote(Outcome.REJECTED_WINDOW, PerasMetrics.RejectReason.WINDOW);
    }
    Optional<PerasEpochContextResolver.BoundedContext> context = resolveContext(round);
    if (context.isEmpty()) {
      return rejectVote(Outcome.DEFERRED_NO_CONTEXT, PerasMetrics.RejectReason.NO_CONTEXT);
    }
    if (isFutureSlot(context.get(), round, vote.boostedBlock())) {
      return rejectVote(Outcome.REJECTED_FUTURE_SLOT, PerasMetrics.RejectReason.FUTURE_SLOT);
    }
    if (voteStore == null) {
      return rejectVote(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
    }
    // Dedup BEFORE crypto via the store's read-only preview. An equivocating (conflicting)
    // vote still proves itself cryptographically before admit() records it — unauthenticated
    // equivocation records are never created.
    PerasVoteStore.Admission preview;
    try {
      preview = voteStore.preCheck(vote);
    } catch (IllegalStateException storeClosed) {
      return rejectVote(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
    }
    switch (preview) {
      case DUPLICATE_IDENTICAL -> {
        return rejectVote(Outcome.REJECTED_DUPLICATE, PerasMetrics.RejectReason.DUPLICATE);
      }
      case ADMITTED, EQUIVOCATION_RECORDED -> {
        // proceed to rate limit + crypto
      }
      case REJECTED_ROUND_OUT_OF_WINDOW -> {
        return rejectVote(Outcome.REJECTED_WINDOW, PerasMetrics.RejectReason.WINDOW);
      }
      case REJECTED_FUTURE_SLOT -> {
        return rejectVote(Outcome.REJECTED_FUTURE_SLOT, PerasMetrics.RejectReason.FUTURE_SLOT);
      }
      case REJECTED_NO_CONTEXT -> {
        return rejectVote(Outcome.DEFERRED_NO_CONTEXT, PerasMetrics.RejectReason.NO_CONTEXT);
      }
      case REJECTED_PER_ROUND_CAP, REJECTED_TOTAL_CAP -> {
        return rejectVote(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
      }
    }
    if (!rateLimiter.tryAcquire(peer)) {
      return rejectVote(Outcome.REJECTED_RATE_LIMITED, PerasMetrics.RejectReason.RATE_LIMITED);
    }
    boolean valid;
    try {
      valid = voteVerifier.verify(context.get(), vote);
    } catch (RuntimeException verifierFailure) {
      valid = false;
    }
    if (!valid) {
      return rejectVote(Outcome.REJECTED_CRYPTO, PerasMetrics.RejectReason.CRYPTO);
    }
    long equivocationsBefore = voteStore.equivocationCount();
    PerasVoteStore.Admission admitted = voteStore.admit(vote);
    return switch (admitted) {
      case ADMITTED -> {
        metrics.voteAdmitted();
        yield Outcome.ADMITTED_VOTE;
      }
      case EQUIVOCATION_RECORDED -> {
        // M-3: count only a genuinely new equivocation record.
        if (voteStore.equivocationCount() > equivocationsBefore) {
          metrics.voteEquivocation();
        }
        yield Outcome.EQUIVOCATION_RECORDED;
      }
      case DUPLICATE_IDENTICAL ->
          rejectVote(Outcome.REJECTED_DUPLICATE, PerasMetrics.RejectReason.DUPLICATE);
      case REJECTED_ROUND_OUT_OF_WINDOW ->
          rejectVote(Outcome.REJECTED_WINDOW, PerasMetrics.RejectReason.WINDOW);
      case REJECTED_FUTURE_SLOT ->
          rejectVote(Outcome.REJECTED_FUTURE_SLOT, PerasMetrics.RejectReason.FUTURE_SLOT);
      case REJECTED_NO_CONTEXT ->
          rejectVote(Outcome.DEFERRED_NO_CONTEXT, PerasMetrics.RejectReason.NO_CONTEXT);
      case REJECTED_PER_ROUND_CAP, REJECTED_TOTAL_CAP ->
          rejectVote(Outcome.REJECTED_STORE, PerasMetrics.RejectReason.STORE);
    };
  }

  // ---- shared stages ----------------------------------------------------------------------------------

  /** {@code round ∈ [minAdmissibleRound, currentRound + 1]} (unsigned; saturates at 2^64-1). */
  private boolean inWindow(PerasRoundNo round) {
    PerasRoundNo current = currentRound.get();
    if (round.compareTo(minAdmissibleRound.get()) < 0) {
      return false;
    }
    if (current.value() == -1L) {
      return true; // no next round exists; nothing is "after current + 1"
    }
    return round.compareTo(new PerasRoundNo(current.value() + 1L)) <= 0;
  }

  private Optional<PerasEpochContextResolver.BoundedContext> resolveContext(PerasRoundNo round) {
    try {
      return resolver.resolve(round).resolvedContext();
    } catch (RuntimeException resolutionFailure) {
      return Optional.empty(); // CON4-3 lock-safe resolver: a miss is a deferral, never a crash
    }
  }

  /**
   * tweag#218 future-slot bound, pre-crypto: a non-Origin boosted block must not sit after its
   * round's first slot. A round-start slot that overflows the unsigned word cannot be exceeded.
   */
  private boolean isFutureSlot(
      PerasEpochContextResolver.BoundedContext context,
      PerasRoundNo round,
      PerasBoostedBlock boostedBlock) {
    if (boostedBlock.point().isEmpty()) {
      return false;
    }
    long roundStart;
    try {
      roundStart = context.roundStartSlot(round);
    } catch (RuntimeException uncomputable) {
      // L-3 alignment (fail-closed): uncomputable round start = future slot, matching
      // PerasVoteStore and PerasCertVerifier.
      return true;
    }
    return Long.compareUnsigned(boostedBlock.point().get().slot(), roundStart) > 0;
  }

  private Outcome rejectCert(Outcome outcome, PerasMetrics.RejectReason reason) {
    metrics.rejected(PerasMetrics.Kind.CERT, reason);
    return outcome;
  }

  private Outcome rejectVote(Outcome outcome, PerasMetrics.RejectReason reason) {
    metrics.rejected(PerasMetrics.Kind.VOTE, reason);
    return outcome;
  }

  /** The rate limiter backing this pipeline (peer cleanup on disconnect). */
  public PerasPeerRateLimiter rateLimiter() {
    return rateLimiter;
  }

  /** The metrics sink backing this pipeline. */
  public PerasMetrics metrics() {
    return metrics;
  }
}
