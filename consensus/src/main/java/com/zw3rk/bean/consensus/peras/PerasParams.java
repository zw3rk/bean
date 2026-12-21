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
import java.util.OptionalLong;

/**
 * The Peras protocol parameters, verified against ouroboros-consensus {@code
 * Ouroboros.Consensus.Peras.Params} ({@code PerasParams}, {@code defaultPerasParams},
 * {@code dijkstraPerasRoundLength}). The consensus CBOR form is the 9-element array
 *
 * <pre>
 *   [ perasIgnoranceRounds, perasCooldownRounds, perasBlockMinSlots, perasCertMaxRounds,
 *     perasCertArrivalThreshold, perasWeight, perasQuorumWeightThreshold,
 *     perasQuorumWeightThresholdSafetyMargin, perasTargetCommitteeSize ]
 * </pre>
 *
 * in exactly that order: seven {@code Word64} counts/weights, the two quorum {@link
 * PerasRational}s, and the target committee size. {@code perasRoundLength} and {@code
 * perasBootstrapRound} are <b>not</b> elements of that array upstream — the round length is a
 * separate era value ({@code dijkstraPerasRoundLength = 90}) and the bootstrap round is ledger
 * PParams key 53 — so they ride on this record as Java-side fields only and are never written to
 * the consensus CBOR. Word fields hold raw unsigned 64-bit words.
 *
 * <p>Two named parameter sets are pinned, never averaged (the derivation formula itself — OC PR
 * #2413 — is still open upstream): {@link #DEFAULT_CONSENSUS} is OC {@code defaultPerasParams}
 * verbatim, and {@link #CIP_0140_FEASIBLE} is the CIP-0140 feasible table ({@code A = R = 300}, {@code
 * K = 780}, {@code n = 900}, {@code τ = ¾·900}) with every other field at its consensus default.
 *
 * @param ignoranceRounds rounds to ignore certs for after entering a cooldown (upstream {@code R})
 * @param cooldownRounds minimum rounds before voting again after a cooldown starts (upstream
 *     {@code K})
 * @param blockMinSlots minimum age in slots of a block before it can be voted for (upstream
 *     {@code L})
 * @param certMaxRounds maximum age for a certificate to be includable, in rounds (upstream {@code
 *     A}; equals {@code ignoranceRounds} in both pinned sets)
 * @param certArrivalThreshold slots into a round by which a cert must arrive for VR-1A (upstream
 *     {@code X})
 * @param weight the boost weight of a certified block (upstream {@code B})
 * @param quorumWeightThreshold the quorum vote-weight threshold ({@code τ})
 * @param quorumWeightThresholdSafetyMargin safety margin over the threshold
 * @param targetCommitteeSize the target voting-committee size ({@code n})
 * @param roundLength slots per Peras round ({@code U}); 90 on Dijkstra upstream
 * @param bootstrapRound the explicit bootstrap round (ledger key 53), empty when unset (null)
 */
public record PerasParams(
    long ignoranceRounds,
    long cooldownRounds,
    long blockMinSlots,
    long certMaxRounds,
    long certArrivalThreshold,
    PerasWeight weight,
    PerasRational quorumWeightThreshold,
    PerasRational quorumWeightThresholdSafetyMargin,
    long targetCommitteeSize,
    long roundLength,
    OptionalLong bootstrapRound) {

  /** Upstream {@code dijkstraPerasRoundLength}: the Dijkstra round length in slots. */
  public static final long DIJKSTRA_ROUND_LENGTH = 90L;

  /**
   * OC {@code defaultPerasParams} ({@code Params.hs}): ignorance 487, cooldown 1928, block-min
   * slots 90, cert-max rounds 487, arrival threshold 30, weight 15, quorum 3/4 + 2/100 margin,
   * committee 800, round length 90.
   */
  public static final PerasParams DEFAULT_CONSENSUS =
      new PerasParams(487, 1928, 90, 487, 30, new PerasWeight(15),
          PerasRational.of(3, 4), PerasRational.of(2, 100), 800, DIJKSTRA_ROUND_LENGTH,
          OptionalLong.empty());

  /**
   * The CIP-0140 feasible table: ignorance/cert-max {@code A = R = 300}, cooldown {@code K = 780},
   * committee {@code n = 900} (so {@code τ = ¾·900 = 675}); block-min slots, arrival threshold,
   * weight, quorum and margin are carried at the consensus defaults above. Recorded as an
   * alternate vector, not silently averaged into {@link #DEFAULT_CONSENSUS}.
   */
  public static final PerasParams CIP_0140_FEASIBLE =
      new PerasParams(300, 780, 90, 300, 30, new PerasWeight(15),
          PerasRational.of(3, 4), PerasRational.of(2, 100), 900, DIJKSTRA_ROUND_LENGTH,
          OptionalLong.empty());

  public PerasParams {
    Objects.requireNonNull(weight, "weight");
    Objects.requireNonNull(quorumWeightThreshold, "quorumWeightThreshold");
    Objects.requireNonNull(quorumWeightThresholdSafetyMargin, "quorumWeightThresholdSafetyMargin");
    Objects.requireNonNull(bootstrapRound, "bootstrapRound");
    if (roundLength <= 0) {
      throw new IllegalArgumentException("peras round length must be positive");
    }
    if (ignoranceRounds == 0L) {
      throw new IllegalArgumentException(
          "peras ignorance rounds R must be positive (degenerate R == 0 refused at ingestion)");
    }
    if (blockMinSlots == 0L) {
      throw new IllegalArgumentException(
          "peras block min slots L must be positive (degenerate L == 0 refused at ingestion)");
    }
    if (bootstrapRound.isPresent()
        && (bootstrapRound.getAsLong() < 0
            || bootstrapRound.getAsLong() > 0xFFFF_FFFFL)) {
      throw new IllegalArgumentException(
          "peras bootstrap round must fit a Word32: " + bootstrapRound.getAsLong());
    }
  }

  /** Upstream {@code defaultPerasParams} — {@link #DEFAULT_CONSENSUS}. */
  public static PerasParams defaultPerasParams() {
    return DEFAULT_CONSENSUS;
  }

  /** The 9 consensus fields with the Dijkstra round length and no bootstrap round. */
  public PerasParams(
      long ignoranceRounds, long cooldownRounds, long blockMinSlots, long certMaxRounds,
      long certArrivalThreshold, PerasWeight weight, PerasRational quorumWeightThreshold,
      PerasRational quorumWeightThresholdSafetyMargin, long targetCommitteeSize) {
    this(ignoranceRounds, cooldownRounds, blockMinSlots, certMaxRounds, certArrivalThreshold,
        weight, quorumWeightThreshold, quorumWeightThresholdSafetyMargin, targetCommitteeSize,
        DIJKSTRA_ROUND_LENGTH, OptionalLong.empty());
  }

  /** A copy of these parameters with a different round length (slots per round). */
  public PerasParams withRoundLength(long newRoundLength) {
    return new PerasParams(ignoranceRounds, cooldownRounds, blockMinSlots, certMaxRounds,
        certArrivalThreshold, weight, quorumWeightThreshold, quorumWeightThresholdSafetyMargin,
        targetCommitteeSize, newRoundLength, bootstrapRound);
  }

  /** A copy of these parameters with an explicit bootstrap round (ledger PParams key 53). */
  public PerasParams withBootstrapRound(long newBootstrapRound) {
    return new PerasParams(ignoranceRounds, cooldownRounds, blockMinSlots, certMaxRounds,
        certArrivalThreshold, weight, quorumWeightThreshold, quorumWeightThresholdSafetyMargin,
        targetCommitteeSize, roundLength, OptionalLong.of(newBootstrapRound));
  }

  /** Write the upstream 9-element consensus array (round length / bootstrap round excluded). */
  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(9);
    w.writeUInt(ignoranceRounds);
    w.writeUInt(cooldownRounds);
    w.writeUInt(blockMinSlots);
    w.writeUInt(certMaxRounds);
    w.writeUInt(certArrivalThreshold);
    weight.writeTo(w);
    quorumWeightThreshold.writeTo(w);
    quorumWeightThresholdSafetyMargin.writeTo(w);
    w.writeUInt(targetCommitteeSize);
    return w;
  }

  /** Read the upstream 9-element array; round length defaults to {@link #DIJKSTRA_ROUND_LENGTH}. */
  public static PerasParams readFrom(CborReader r) {
    PerasCbor.requireArray(r, 9, "PerasParams");
    long ignoranceRounds = r.readUInt();
    long cooldownRounds = r.readUInt();
    long blockMinSlots = r.readUInt();
    long certMaxRounds = r.readUInt();
    long certArrivalThreshold = r.readUInt();
    PerasWeight weight = PerasWeight.readFrom(r);
    PerasRational quorum = PerasRational.readFrom(r);
    PerasRational margin = PerasRational.readFrom(r);
    long targetCommitteeSize = r.readUInt();
    return new PerasParams(ignoranceRounds, cooldownRounds, blockMinSlots, certMaxRounds,
        certArrivalThreshold, weight, quorum, margin, targetCommitteeSize);
  }

  public byte[] encode() {
    return writeTo(new CborWriter(64)).toByteArray();
  }

  public static PerasParams decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasParams params = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasParams");
    return params;
  }
}
