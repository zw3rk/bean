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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Read-only Peras status snapshot (Wave P4's local query seam): the current/min-admissible
 * rounds, latest cert round, store sizes, duplicate-winner/equivocation totals, weight-snapshot
 * fingerprint, active diffusion peers, and the epoch-context resolver's retained round bounds.
 *
 * <p>This is deliberately <b>not</b> a new LocalStateQuery wire query: LSQ query tags are the
 * upstream-typed enum, and inventing a tag would break interop (an upstream server must refuse
 * unknown queries, and ours must never emit one). The snapshot is the seam a bean-local status
 * endpoint (or a future LSQ extension negotiated outside the upstream tag space) serves
 * verbatim; its CBOR form below is that endpoint's payload. Existing N2C queries are untouched.
 *
 * @param currentRound the admission window's current round
 * @param minAdmissibleRound the oldest admissible round
 * @param latestCertRound the newest admitted cert round, when any cert has been seen
 * @param certCount canonical certs retained by the cert store
 * @param voteCount votes retained by the vote store
 * @param duplicateWinnerCount total {@code MultipleWinnersInRound} observations
 * @param equivocationCount total distinct vote equivocations observed
 * @param weightSnapshotFingerprint current {@link PerasWeightSnapshot} fingerprint
 * @param activePeers peers with a live Peras diffusion session
 * @param resolverBoundsLow first round covered by the retained epoch contexts (0 if none)
 * @param resolverBoundsHigh exclusive end of the retained epoch contexts (0 if none)
 */
public record PerasStatusSnapshot(
    PerasRoundNo currentRound,
    PerasRoundNo minAdmissibleRound,
    Optional<PerasRoundNo> latestCertRound,
    int certCount,
    int voteCount,
    long duplicateWinnerCount,
    long equivocationCount,
    long weightSnapshotFingerprint,
    long activePeers,
    PerasRoundNo resolverBoundsLow,
    PerasRoundNo resolverBoundsHigh) {

  public PerasStatusSnapshot {
    Objects.requireNonNull(currentRound, "currentRound");
    Objects.requireNonNull(minAdmissibleRound, "minAdmissibleRound");
    Objects.requireNonNull(latestCertRound, "latestCertRound");
    Objects.requireNonNull(resolverBoundsLow, "resolverBoundsLow");
    Objects.requireNonNull(resolverBoundsHigh, "resolverBoundsHigh");
  }

  /**
   * Snapshot the live stores/metrics. Either store may be {@code null} (contributes 0/empty);
   * callbacks are invoked outside every store lock (each store is read atomically on its own).
   */
  public static PerasStatusSnapshot snapshot(
      PerasCertStore certStore,
      PerasVoteStore voteStore,
      PerasEpochContextResolver resolver,
      PerasMetrics metrics,
      Supplier<PerasRoundNo> currentRound,
      Supplier<PerasRoundNo> minAdmissibleRound) {
    Objects.requireNonNull(resolver, "resolver");
    Objects.requireNonNull(metrics, "metrics");
    Objects.requireNonNull(currentRound, "currentRound");
    Objects.requireNonNull(minAdmissibleRound, "minAdmissibleRound");
    PerasRoundNo[] bounds = resolver.bounds();
    Optional<PerasRoundNo> latest =
        certStore == null ? Optional.empty() : certStore.latestCertSeen().map(s -> s.roundNo());
    return new PerasStatusSnapshot(
        currentRound.get(),
        minAdmissibleRound.get(),
        latest,
        certStore == null ? 0 : certStore.size(),
        voteStore == null ? 0 : voteStore.size(),
        certStore == null ? 0 : certStore.duplicateWinnerCount(),
        voteStore == null ? 0 : voteStore.equivocationCount(),
        certStore == null ? metrics.weightSnapshotFingerprint() : certStore.weightSnapshot().fingerprint(),
        metrics.activePeers(),
        bounds[0],
        bounds[1]);
  }

  /**
   * The bean-local status payload: {@code [currentRound, minAdmissibleRound, latestCertRound?
   * (uint; 0 with the next element false when absent), hasLatest, certCount, voteCount,
   * duplicateWinners, equivocators, fingerprint, activePeers, boundsLow, boundsHigh]} — twelve
   * elements, rounds/fingerprint as unsigned words.
   */
  public byte[] encode() {
    CborWriter w = new CborWriter(128);
    w.writeArrayHeader(12);
    currentRound.writeTo(w);
    minAdmissibleRound.writeTo(w);
    w.writeUInt(latestCertRound.map(PerasRoundNo::value).orElse(0L));
    w.writeBool(latestCertRound.isPresent());
    w.writeUInt(certCount);
    w.writeUInt(voteCount);
    w.writeUInt(duplicateWinnerCount);
    w.writeUInt(equivocationCount);
    w.writeUInt(weightSnapshotFingerprint);
    w.writeUInt(activePeers);
    resolverBoundsLow.writeTo(w);
    resolverBoundsHigh.writeTo(w);
    return w.toByteArray();
  }

  /** Inverse of {@link #encode()}. */
  public static PerasStatusSnapshot decode(byte[] encoded) {
    CborReader r =
        new CborReader(java.lang.foreign.MemorySegment.ofArray(Objects.requireNonNull(encoded, "encoded")));
    long arity = r.readArrayHeader();
    if (arity != 12) {
      throw new com.zw3rk.bean.cbor.CborException("PerasStatusSnapshot: expected 12 elements");
    }
    PerasRoundNo current = PerasRoundNo.readFrom(r);
    PerasRoundNo min = PerasRoundNo.readFrom(r);
    long latestRaw = r.readUInt();
    boolean hasLatest = r.readBool();
    long certsRaw = r.readUInt();
    long votesRaw = r.readUInt();
    if (Long.compareUnsigned(certsRaw, Integer.MAX_VALUE) > 0
        || Long.compareUnsigned(votesRaw, Integer.MAX_VALUE) > 0) {
      throw new com.zw3rk.bean.cbor.CborException(
          "PerasStatusSnapshot: cert/vote count out of int range");
    }
    int certs = (int) certsRaw;
    int votes = (int) votesRaw;
    long dups = r.readUInt();
    long equivs = r.readUInt();
    long fingerprint = r.readUInt();
    long peers = r.readUInt();
    PerasRoundNo low = PerasRoundNo.readFrom(r);
    PerasRoundNo high = PerasRoundNo.readFrom(r);
    if (r.hasRemaining()) {
      throw new com.zw3rk.bean.cbor.CborException("PerasStatusSnapshot: trailing bytes");
    }
    return new PerasStatusSnapshot(
        current,
        min,
        hasLatest ? Optional.of(new PerasRoundNo(latestRaw)) : Optional.empty(),
        certs,
        votes,
        dups,
        equivs,
        fingerprint,
        peers,
        low,
        high);
  }
}
