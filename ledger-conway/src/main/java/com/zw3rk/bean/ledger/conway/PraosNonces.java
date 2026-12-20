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
package com.zw3rk.bean.ledger.conway;

/**
 * The Praos chain-level nonces (the {@code PraosState} in a snapshot's headerState), which drive
 * randomness and VRF leader election:
 *
 * <ul>
 *   <li>{@code epoch} — seeds {@code mkInputVRF} for leadership this epoch;
 *   <li>{@code evolving} — accumulates each applied block's VRF contribution;
 *   <li>{@code candidate} — the evolving nonce, frozen a randomness-stability window before the
 *       epoch ends; it seeds the next epoch;
 *   <li>{@code lab} — the last applied block's header hash, as a nonce;
 *   <li>{@code lastEpochBlock} — the previous epoch's last-block nonce, combined with {@code
 *       candidate} to form the next epoch nonce;
 *   <li>{@code previousEpochNonce} — the epoch nonce of the epoch before the current one: at an
 *       epoch boundary the outgoing {@code epoch} value is stored here. It is <b>cert-validation
 *       state only</b> (ledger-side previous-epoch Peras certificate verification needs it);
 *       Praos leadership election NEVER reads it — {@code mkInputVRF} seeds from {@code epoch}
 *       alone. Threading it means a snapshot's field 6 is decoded instead of skipped, and a
 *       checkpoint persists it, so a resume after an epoch crossing keeps both nonces.
 * </ul>
 *
 * Verified against ouroboros-consensus {@code Ouroboros.Consensus.Protocol.Praos}
 * (tickChainDepState / reupdateChainDepState) and {@code PolyPraos.hs} ({@code
 * praosStatePreviousEpochNonce}, field 6 of the snapshot's PraosState array, set at a tick to the
 * outgoing epoch nonce "needed to validate Peras certificates when they appear in blocks").
 */
public record PraosNonces(
    Nonce epoch,
    Nonce evolving,
    Nonce candidate,
    Nonce lab,
    Nonce lastEpochBlock,
    Nonce previousEpochNonce) {

  public PraosNonces {
    java.util.Objects.requireNonNull(epoch, "epoch nonce");
    java.util.Objects.requireNonNull(evolving, "evolving nonce");
    java.util.Objects.requireNonNull(candidate, "candidate nonce");
    java.util.Objects.requireNonNull(lab, "lab nonce");
    java.util.Objects.requireNonNull(lastEpochBlock, "lastEpochBlock nonce");
    java.util.Objects.requireNonNull(previousEpochNonce, "previousEpochNonce");
  }

  /**
   * The pre-Peras (5-field) constructor, kept intact for every existing caller: the previous-epoch
   * nonce defaults to {@link Nonce#NEUTRAL}, exactly as a legacy BNP2 nonce checkpoint (which
   * predates the field) resumes.
   */
  public PraosNonces(Nonce epoch, Nonce evolving, Nonce candidate, Nonce lab, Nonce lastEpochBlock) {
    this(epoch, evolving, candidate, lab, lastEpochBlock, Nonce.NEUTRAL);
  }

  /**
   * The bare evolving step: the evolving nonce absorbs a block's VRF output ({@code evolving ⭒
   * fromVrfOutput(output)}), leaving candidate/lab untouched. Prefer {@link #applyBlock} for the
   * full per-block transition (which also freezes the candidate and updates {@code lab}); this
   * primitive exists for callers that only need the running evolving value.
   */
  public PraosNonces evolveWith(byte[] vrfOutput) {
    return new PraosNonces(
        epoch,
        evolving.combine(Nonce.fromVrfOutput(vrfOutput)),
        candidate,
        lab,
        lastEpochBlock,
        previousEpochNonce);
  }

  /**
   * The full per-block nonce transition (ouroboros-consensus {@code reupdateChainDepState}):
   *
   * <ul>
   *   <li>{@code evolving' = evolving ⭒ fromVrfOutput(vrfOutput)} — the running randomness;
   *   <li>{@code candidate' = evolving'} while {@code slot + stabilityWindow < firstSlotNextEpoch},
   *       otherwise the candidate <em>freezes</em> at its current value — the frozen candidate
   *       seeds the next epoch, so randomness is stable across the boundary (H-10);
   *   <li>{@code lab' = labNonce} — the last-applied-block nonce, which ouroboros-consensus derives
   *       as {@code prevHashToNonce(hvPrevHash b)}: the header's <em>prev-hash</em> (the parent's
   *       hash) cast directly to a nonce (neutral at the genesis successor), <em>not</em> this
   *       header's own hash. It becomes the next epoch boundary's {@code lastEpochBlock}.
   * </ul>
   *
   * @param labNonce the last-applied-block nonce — the caller passes {@code prevHashToNonce} of
   *     this header (its prev-hash), per ouroboros-consensus {@code reupdateChainDepState}
   * @param firstSlotNextEpoch the first slot of the next epoch (the current epoch's exclusive end)
   * @param stabilityWindow the randomness-stabilisation window in slots (e.g. {@code 4k/f})
   */
  public PraosNonces applyBlock(
      byte[] vrfOutput, Nonce labNonce, long slot, long firstSlotNextEpoch, long stabilityWindow) {
    return applyContribution(
        Nonce.fromVrfOutput(vrfOutput), labNonce, slot, firstSlotNextEpoch, stabilityWindow);
  }

  /**
   * As {@link #applyBlock} but with the block's nonce <em>contribution</em> supplied directly, so
   * the caller chooses the era-appropriate derivation: {@link Nonce#fromVrfOutput} for Praos
   * (Babbage+), {@link Nonce#fromTPraosNonceVrf} for TPraos (Shelley→Alonzo). Used by a
   * from-genesis replay that crosses the TPraos→Praos boundary; the rest of the transition (evolve,
   * candidate freeze, lab) is identical across eras. The {@code stabilityWindow} is also
   * era-dependent — 3k/f for TPraos and Babbage (erratum 17.3), 4k/f for Conway — and is the
   * caller's choice.
   */
  public PraosNonces applyContribution(
      Nonce contribution,
      Nonce labNonce,
      long slot,
      long firstSlotNextEpoch,
      long stabilityWindow) {
    Nonce evolved = evolving.combine(contribution);
    boolean beforeFreeze = slot + stabilityWindow < firstSlotNextEpoch;
    Nonce frozenCandidate = beforeFreeze ? evolved : candidate;
    return new PraosNonces(epoch, evolved, frozenCandidate, labNonce, lastEpochBlock, previousEpochNonce);
  }

  /**
   * The epoch-boundary transition (ouroboros-consensus {@code tickChainDepState}): the new epoch
   * nonce is {@code candidate ⭒ lastEpochBlock} (no extra-entropy term in consensus-Praos), the
   * outgoing {@code epoch} nonce is stored as {@code previousEpochNonce} (cert-validation state
   * for the epoch just ended — never a leadership seed), and the last-epoch-block nonce advances
   * to {@code lab}. The candidate and evolving nonces carry over — the next block's {@link
   * #applyBlock} resumes the candidate tracking the evolving value (H-10).
   */
  public PraosNonces tickEpoch() {
    return new PraosNonces(candidate.combine(lastEpochBlock), evolving, candidate, lab, lab, epoch);
  }

  /** The next epoch's nonce at a boundary: {@code candidate ⭒ lastEpochBlock}. */
  public Nonce nextEpochNonce() {
    return candidate.combine(lastEpochBlock);
  }
}
