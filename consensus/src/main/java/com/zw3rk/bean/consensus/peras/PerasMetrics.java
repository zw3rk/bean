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

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Peras diffusion counters and gauges (Wave P4), in Bean's Prometheus conventions: atomic counters
 * plus a {@link #prometheus()} text rendering ({@code bean_peras_*}) that node-app registers as a
 * {@code MetricsSections} section when Peras is enabled. With Peras off nothing registers a section
 * and {@code /metrics} is unchanged.
 */
public final class PerasMetrics {

  /** Which object kind a counter describes. */
  public enum Kind {
    CERT,
    VOTE
  }

  /** Why the pre-crypto admission pipeline refused an object (cheap-to-expensive order). */
  public enum RejectReason {
    SIZE,
    SYNTAX,
    WINDOW,
    FUTURE_SLOT,
    DUPLICATE,
    PRUNED,
    RATE_LIMITED,
    NO_CONTEXT,
    CRYPTO,
    STORE
  }

  private final AtomicLong certsReceived = new AtomicLong();
  private final AtomicLong votesReceived = new AtomicLong();
  private final AtomicLong certsAdmitted = new AtomicLong();
  private final AtomicLong votesAdmitted = new AtomicLong();
  private final AtomicLong duplicateWinnerAlerts = new AtomicLong();
  private final AtomicLong voteEquivocations = new AtomicLong();
  private final Map<RejectReason, AtomicLong> certRejected = new EnumMap<>(RejectReason.class);
  private final Map<RejectReason, AtomicLong> voteRejected = new EnumMap<>(RejectReason.class);

  /** Why the producer voter declined to cast a vote this round (Wave P5). */
  public enum SkipReason {
    NO_EPOCH_CONTEXT,
    NOT_COMMITTEE_MEMBER,
    KEY_MISMATCH,
    NOT_ELIGIBLE_VRF,
    VOTING_RULES_DENIED,
    /** R2 L-3.1: WAL replay found our identical vote already in the store (idempotent). */
    ALREADY_VOTED_IN_ROUND,
    WAL_CLOSED
  }

  private final AtomicLong votesCast = new AtomicLong();
  private final AtomicLong equivocationGuardTriggered = new AtomicLong();
  private final Map<SkipReason, AtomicLong> votingSkipped = new EnumMap<>(SkipReason.class);

  private final AtomicLong currentRound = new AtomicLong();
  private final AtomicLong latestCertRound = new AtomicLong();
  private final AtomicLong weightSnapshotFingerprint = new AtomicLong();
  private final AtomicLong activePeers = new AtomicLong();

  public PerasMetrics() {
    for (RejectReason reason : RejectReason.values()) {
      certRejected.put(reason, new AtomicLong());
      voteRejected.put(reason, new AtomicLong());
    }
    for (SkipReason reason : SkipReason.values()) {
      votingSkipped.put(reason, new AtomicLong());
    }
  }

  public void certReceived() {
    certsReceived.incrementAndGet();
  }

  public void voteReceived() {
    votesReceived.incrementAndGet();
  }

  public void certAdmitted() {
    certsAdmitted.incrementAndGet();
  }

  public void voteAdmitted() {
    votesAdmitted.incrementAndGet();
  }

  /** Record one rejection at pipeline stage {@code reason} for {@code kind}. */
  public void rejected(Kind kind, RejectReason reason) {
    (kind == Kind.CERT ? certRejected : voteRejected).get(reason).incrementAndGet();
  }

  /** A cryptographically-valid conflicting cert was quarantined (never a crash). */
  public void duplicateWinnerAlert() {
    duplicateWinnerAlerts.incrementAndGet();
  }

  /** A cryptographically-valid equivocating vote was recorded by the vote store. */
  public void voteEquivocation() {
    voteEquivocations.incrementAndGet();
  }

  /** Record one own vote cast (or restored from the WAL) by the producer voter (Wave P5). */
  public void voteCast() {
    votesCast.incrementAndGet();
  }

  /** Record one round the producer voter declined to vote in, by reason (Wave P5). */
  public void votingSkipped(SkipReason reason) {
    votingSkipped.get(Objects.requireNonNull(reason, "reason")).incrementAndGet();
  }

  /** Record the own-vote anti-equivocation guard refusing a conflicting second vote (Wave P5). */
  public void equivocationGuardTriggered() {
    equivocationGuardTriggered.incrementAndGet();
  }

  public long votesCast() {
    return votesCast.get();
  }

  public long equivocationGuardTriggeredCount() {
    return equivocationGuardTriggered.get();
  }

  public long votingSkippedCount(SkipReason reason) {
    return votingSkipped.get(Objects.requireNonNull(reason, "reason")).get();
  }

  public void setCurrentRound(PerasRoundNo round) {
    currentRound.set(round.value());
  }

  /** Monotonic: the gauge only ever advances (unsigned) to the newest admitted cert round. */
  public void observeCertRound(PerasRoundNo round) {
    while (true) {
      long current = latestCertRound.get();
      if (Long.compareUnsigned(round.value(), current) <= 0) {
        return;
      }
      if (latestCertRound.compareAndSet(current, round.value())) {
        return;
      }
    }
  }

  public void setWeightSnapshotFingerprint(long fingerprint) {
    weightSnapshotFingerprint.set(fingerprint);
  }

  public void peerConnected() {
    activePeers.incrementAndGet();
  }

  public void peerDisconnected() {
    while (true) {
      long current = activePeers.get();
      if (current <= 0 || activePeers.compareAndSet(current, current - 1)) {
        return;
      }
    }
  }

  public long certsReceived() {
    return certsReceived.get();
  }

  public long votesReceived() {
    return votesReceived.get();
  }

  public long certsAdmitted() {
    return certsAdmitted.get();
  }

  public long votesAdmitted() {
    return votesAdmitted.get();
  }

  public long rejectedCount(Kind kind, RejectReason reason) {
    return (kind == Kind.CERT ? certRejected : voteRejected).get(reason).get();
  }

  public long duplicateWinnerAlerts() {
    return duplicateWinnerAlerts.get();
  }

  public long voteEquivocations() {
    return voteEquivocations.get();
  }

  public PerasRoundNo currentRound() {
    return new PerasRoundNo(currentRound.get());
  }

  public PerasRoundNo latestCertRound() {
    return new PerasRoundNo(latestCertRound.get());
  }

  public long weightSnapshotFingerprint() {
    return weightSnapshotFingerprint.get();
  }

  public long activePeers() {
    return activePeers.get();
  }

  /** Prometheus text ({@code bean_peras_*}); every series prints even at zero. */
  public String prometheus() {
    StringBuilder out = new StringBuilder(1024);
    counter(
        out,
        "bean_peras_certs_received_total",
        "Peras certs received via ObjectDiffusion",
        certsReceived.get());
    counter(
        out,
        "bean_peras_votes_received_total",
        "Peras votes received via ObjectDiffusion",
        votesReceived.get());
    counter(
        out,
        "bean_peras_certs_admitted_total",
        "Peras certs admitted to the cert store",
        certsAdmitted.get());
    counter(
        out,
        "bean_peras_votes_admitted_total",
        "Peras votes admitted to the vote store",
        votesAdmitted.get());
    counter(
        out,
        "bean_peras_duplicate_winner_alerts_total",
        "MultipleWinnersInRound alerts (valid conflicting certs quarantined)",
        duplicateWinnerAlerts.get());
    counter(
        out,
        "bean_peras_vote_equivocations_total",
        "Equivocating votes recorded (valid, refused from quorum)",
        voteEquivocations.get());
    out.append(
        "# HELP bean_peras_admission_rejected_total Peras objects rejected by the admission"
            + " pipeline, by stage\n");
    out.append("# TYPE bean_peras_admission_rejected_total counter\n");
    for (RejectReason reason : RejectReason.values()) {
      String label = reason.name().toLowerCase(Locale.ROOT);
      out.append("bean_peras_admission_rejected_total{kind=\"cert\",reason=\"").append(label).append("\"} ")
          .append(certRejected.get(reason).get()).append('\n');
      out.append("bean_peras_admission_rejected_total{kind=\"vote\",reason=\"").append(label).append("\"} ")
          .append(voteRejected.get(reason).get()).append('\n');
    }
    gauge(out, "bean_peras_current_round", "Current Peras round (unsigned)", Long.toUnsignedString(currentRound.get()));
    gauge(out, "bean_peras_latest_cert_round", "Latest admitted Peras cert round (unsigned)", Long.toUnsignedString(latestCertRound.get()));
    // L-2: a 64-bit fingerprint exported as float64 silently drops its low bits; the hex-label
    // info series carries the exact value (value 1 is the conventional info-metric payload).
    out.append(
        "# HELP bean_peras_weight_snapshot_info Peras weight snapshot fingerprint (hex label; exact"
            + " 64-bit)\n");
    out.append("# TYPE bean_peras_weight_snapshot_info gauge\n");
    out.append("bean_peras_weight_snapshot_info{fingerprint=\"0x")
        .append(String.format("%016x", weightSnapshotFingerprint.get())).append("\"} 1\n");
    gauge(out, "bean_peras_active_peers", "Peers with a live Peras diffusion session", Long.toString(activePeers.get()));
    counter(out, "bean_peras_votes_cast_total", "Own votes cast (or restored) by the producer voter", votesCast.get());
    counter(out, "bean_peras_equivocation_guard_triggered_total", "Conflicting second own votes refused by the anti-equivocation WAL guard", equivocationGuardTriggered.get());
    out.append("# HELP bean_peras_voting_skipped_total Producer-voter rounds skipped, by reason\n");
    out.append("# TYPE bean_peras_voting_skipped_total counter\n");
    for (SkipReason reason : SkipReason.values()) {
      out.append("bean_peras_voting_skipped_total{reason=\"")
          .append(reason.name().toLowerCase(Locale.ROOT))
          .append("\"} ")
          .append(votingSkipped.get(reason).get())
          .append('\n');
    }
    return out.toString();
  }

  private static void counter(StringBuilder out, String name, String help, long value) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" counter\n");
    out.append(name).append(' ').append(value).append('\n');
  }

  private static void gauge(StringBuilder out, String name, String help, String value) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" gauge\n");
    out.append(name).append(' ').append(value).append('\n');
  }
}
