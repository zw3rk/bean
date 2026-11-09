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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.Optional;

/**
 * From-genesis VRF leadership verification (genesis-sync M8.2): reconstruct the chain's epoch nonce
 * from the genesis initial nonce η₀ and verify <em>every</em> block's VRF certificate against it,
 * across the TPraos→Praos era boundary. This is the consensus half of validating a chain from
 * genesis — the leadership randomness — pairing with the ledger replay ({@code UtxoProjection}).
 *
 * <p><b>How the nonce reconstructs.</b> The state is a {@link PraosNonces} (evolving / candidate /
 * epoch / lab / lastEpochBlock), seeded at η₀ ({@code evolving = candidate = epoch = η₀}, lab and
 * lastEpochBlock neutral — cardano-ledger {@code initialChainDepState}). Per block it (1) ticks any
 * crossed epoch boundaries ({@code epochNonce = candidate ⭒ lastEpochBlock}), (2) verifies the VRF
 * against the current epoch nonce, then (3) folds the block's contribution into the evolving nonce
 * and freezes the candidate a stability window before the epoch ends.
 *
 * <p><b>Era differences</b> (both confirmed against the real Preview chain — all 4,367,141 blocks,
 * Alonzo→Babbage→Conway, verify):
 *
 * <ul>
 *   <li><b>VRF</b>: TPraos (Shelley–Alonzo) carries two certs (nonce + leader), verified by {@link
 *       TPraosVrf}; Praos (Babbage onward) carries one, verified via {@link
 *       LeaderElection#vrfInput} + {@link Vrf}.
 *   <li><b>Nonce contribution</b>: TPraos folds {@link Nonce#fromTPraosNonceVrf} (the nonce VRF
 *       output, single hash); Praos folds {@link Nonce#fromVrfOutput} (the leader VRF output, "N"
 *       double hash).
 *   <li><b>Candidate-freeze window</b>: <b>3k/f</b> for TPraos <em>and</em> Babbage (erratum 17.3
 *       backwards-compatibility — ouroboros-consensus {@code partialConsensusConfigBabbage}),
 *       <b>4k/f</b> for Conway.
 * </ul>
 *
 * <p>This verifies the VRF's cryptographic validity and the nonce chain; it does <em>not</em> check
 * the leader-stake <em>threshold</em> (that the issuer's σ cleared the bar), which needs the
 * per-epoch stake distribution — the remaining piece of the full leadership check ({@link
 * LeaderElection#isLeader}). Not thread-safe: drive blocks in chain order from one thread.
 */
public final class GenesisVrfReplay {

  private final EpochBoundaries epochs;
  private final long tpraosBabbageWindow; // ceil(3k/f) — TPraos + Babbage candidate freeze
  private final long conwayWindow; // ceil(4k/f) — Conway candidate freeze

  private PraosNonces nonces;
  private long currentEpoch;
  // #137: whether the candidate that seeds the NEXT epoch has already frozen — i.e. the fold has
  // folded a block at/after the current epoch's randomness-stabilisation boundary (slot + window >=
  // firstSlotNextEpoch), so {@link #nextEpochNonce()} is FINAL (it no longer tracks the evolving
  // nonce). Reset to false when a boundary is crossed (the new epoch's candidate resumes evolving).
  private boolean candidateFrozen = false;

  /**
   * @param initialNonce η₀ — the chain's initial (Shelley) nonce (see {@link
   *     TPraosVrf#initialNonce})
   * @param epochs the slot↔epoch mapping ({@link EpochBoundaries#uniform} for no-Byron chains like
   *     Preview; node-app's {@code EpochSchedule} for Byron-prefix networks like preprod/mainnet)
   * @param securityParam k (Preview: 432; preprod/mainnet: 2160)
   * @param activeSlotCoeff f (0.05)
   */
  public GenesisVrfReplay(
      byte[] initialNonce, EpochBoundaries epochs, long securityParam, double activeSlotCoeff) {
    this.epochs = epochs;
    this.tpraosBabbageWindow = (long) Math.ceil(3.0 * securityParam / activeSlotCoeff);
    this.conwayWindow = (long) Math.ceil(4.0 * securityParam / activeSlotCoeff);
    Nonce e0 = new Nonce(initialNonce);
    this.nonces = new PraosNonces(e0, e0, e0, Nonce.NEUTRAL, Nonce.NEUTRAL);
    this.currentEpoch = epochs.epochOf(0);
  }

  /** The epoch nonce currently in effect (after the last applied block's epoch ticks). */
  public Nonce epochNonce() {
    return nonces.epoch();
  }

  /**
   * The projected η of the epoch <em>after</em> {@link #currentEpoch()} — {@code candidate ⭒
   * lastEpochBlock} ({@link PraosNonces#nextEpochNonce()}). Final only once the chain has passed
   * the next epoch's randomness-stabilisation window (the candidate freezes there); before that it
   * still tracks the evolving candidate. A from-genesis producer's leadership-schedule emitter
   * gates the next-epoch schedule on that freeze, so a not-yet-frozen value here is never
   * published.
   */
  public Nonce nextEpochNonce() {
    return nonces.nextEpochNonce();
  }

  /** The full maintained Praos nonce state (epoch/evolving/candidate/lab/lastEpochBlock). */
  public PraosNonces nonces() {
    return nonces;
  }

  /** The epoch of the last applied block. */
  public long currentEpoch() {
    return currentEpoch;
  }

  /** Conway and Dijkstra candidate-freeze window, {@code ceil(4k/f)} slots. */
  public long conwayStabilityWindow() {
    return conwayWindow;
  }

  /** Shelley through Babbage candidate-freeze window, {@code ceil(3k/f)} slots (erratum 17.3). */
  public long tpraosBabbageStabilityWindow() {
    return tpraosBabbageWindow;
  }

  /**
   * #137: whether the candidate seeding the epoch <em>after</em> {@link #currentEpoch()} has
   * already frozen — the fold has folded a block at/after the current epoch's
   * randomness-stabilisation boundary (⌈4k/f⌉ slots before the epoch end), so {@link
   * #nextEpochNonce()} is <b>final</b> and safe to forge the next epoch's leadership with. Before
   * the freeze the next-epoch η is still the evolving candidate (provisional) and must not be
   * published. This is the exact predicate the leadership-schedule emitter gates its next-epoch
   * schedule on ({@code LeadershipScheduleEmitter.epochNonceStableFrom}); exposing it lets the
   * <em>producer</em>'s η source answer for {@code currentEpoch()+1} in the boundary window (the
   * wall-clock epoch is one ahead of the last folded block's epoch), instead of force-vetoing every
   * early-epoch leader slot with {@code no_eta}.
   */
  public boolean nextEpochNonceFrozen() {
    return candidateFrozen;
  }

  /**
   * Verify {@code block}'s VRF against the reconstructed epoch nonce, then advance the nonce state.
   * Blocks must be supplied in chain (slot) order. Returns {@code false} iff the VRF does not
   * verify (a wrong nonce reconstruction or a forged/invalid certificate).
   */
  public boolean verifyAndAdvance(SegwitBlock block) {
    // Resolve the era once and dispatch on it (via the Era registry / ConsensusProtocol), rather
    // than on raw block-arm thresholds — so the TPraos/Praos choice and the candidate-freeze window
    // are exhaustive over Era and a newly added era forces a compile-time decision here.
    Era era =
        block
            .era()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "GenesisVrfReplay: unrecognised block arm " + block.blockArm()));
    boolean tpraos = ConsensusProtocol.forEra(era) == ConsensusProtocol.TPRAOS;

    long slot;
    byte[] vrfVkey;
    Optional<byte[]> prevHash;
    Nonce contribution;
    // Decode the era's header, capturing slot / VRF inputs / the nonce contribution.
    TPraosHeader tHeader = null;
    PraosHeader pHeader = null;
    if (tpraos) {
      tHeader = TPraosHeader.decode(block.header());
      slot = tHeader.slot();
      vrfVkey = tHeader.vrfVkey();
      prevHash = tHeader.prevHash();
      contribution = Nonce.fromTPraosNonceVrf(tHeader.nonceVrf().output());
    } else {
      pHeader = PraosHeader.decode(block.header());
      slot = pHeader.slot();
      vrfVkey = pHeader.vrfVkey();
      prevHash = pHeader.prevHash();
      contribution = Nonce.fromVrfOutput(pHeader.vrfResult().output());
    }

    // Tick across any epoch boundaries this block crosses (Byron-prefix aware) — BEFORE verifying,
    // since the VRF is checked against the block's own epoch nonce. The tick is computed on the
    // side and committed only if the VRF verifies: a rejected header must not leave the replay's
    // chain-dependent state advanced (ZD113).
    long blockEpoch = epochs.epochOf(slot);
    boolean crossesBoundary = currentEpoch < blockEpoch;
    PraosNonces ticked = crossesBoundary ? nonces.tickEpoch() : nonces;

    byte[] epochNonce = ticked.epoch().isNeutral() ? new byte[0] : ticked.epoch().value();

    boolean ok;
    if (tpraos) {
      ok = TPraosVrf.verify(tHeader, epochNonce).isPresent();
    } else {
      Optional<byte[]> out =
          Vrf.verify(
              vrfVkey, LeaderElection.vrfInput(slot, epochNonce), pHeader.vrfResult().proof());
      ok = out.isPresent() && Arrays.equals(out.get(), pHeader.vrfResult().output());
    }
    if (!ok) {
      return false;
    }
    if (crossesBoundary) {
      nonces = ticked;
      currentEpoch = blockEpoch;
      candidateFrozen = false; // #137: the new epoch's candidate resumes evolving from here
    }

    // Advance: fold the contribution, freeze the candidate with the era's window (erratum 17.3).
    foldContribution(era, slot, prevHash, contribution);
    return true;
  }

  /**
   * Fold a <b>trusted</b> settled block's nonce contribution into the chain state <em>without</em>
   * re-verifying its VRF certificate. For driving the from-genesis nonce chain off the local
   * durable store — the blocks bean already followed/validated and persisted ({@code ChainDb}), so
   * the VRF crypto need not (and on bean's <em>own</em> forged tip cannot meaningfully) be
   * re-checked: just the nonce evolution (epoch tick → contribution fold → candidate freeze),
   * identical to the fold half of {@link #verifyAndAdvance}. Blocks must be supplied in chain
   * (slot) order; idempotency / re-delivery is the caller's concern.
   *
   * @throws IllegalStateException if the block's arm is unrecognised (an unparsable era)
   */
  public void advanceTrusted(SegwitBlock block) {
    advanceTrusted(block.blockArm(), block.header());
  }

  /**
   * As {@link #advanceTrusted(SegwitBlock)} but from the block's <b>arm + raw header bytes</b>
   * directly — the nonce only needs the header (the VRF output + slot + prev-hash), not the body
   * segments. Lets a caller that decodes the full block another way (e.g. the network layer's
   * {@code BlockView}, which strips the BlockFetch tag-24 wrapper that {@link SegwitBlock#decode}
   * does not, and parses the Dijkstra arm-8 ranking block) feed the fold without reconstructing a
   * {@code SegwitBlock} or re-cloning the body segments. The arm picks the era (and so the
   * TPraos/Praos header shape + the candidate-freeze window).
   *
   * @throws IllegalStateException if the arm is unrecognised (an unparsable era)
   */
  public void advanceTrusted(int blockArm, byte[] headerCbor) {
    Era era =
        Era.forBlockArm(blockArm)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "GenesisVrfReplay: unrecognised block arm " + blockArm));
    boolean tpraos = ConsensusProtocol.forEra(era) == ConsensusProtocol.TPRAOS;
    long slot;
    Optional<byte[]> prevHash;
    Nonce contribution;
    if (tpraos) {
      TPraosHeader h = TPraosHeader.decode(headerCbor);
      slot = h.slot();
      prevHash = h.prevHash();
      contribution = Nonce.fromTPraosNonceVrf(h.nonceVrf().output());
    } else {
      PraosHeader h = PraosHeader.decode(headerCbor);
      slot = h.slot();
      prevHash = h.prevHash();
      contribution = Nonce.fromVrfOutput(h.vrfResult().output());
    }
    tickTo(slot);
    foldContribution(era, slot, prevHash, contribution);
  }

  /**
   * Fold a trusted <b>Praos</b> (Babbage+) block's contribution from its <em>already-decoded</em>
   * header fields — the certified VRF output, slot, and prev-hash — instead of re-parsing the raw
   * header CBOR. For a caller that decoded the header with a <b>lenient</b> reader (the network
   * layer's {@code BlockHeader.readPraosFields}, which reads {@code header_body} fields
   * positionally and does <em>not</em> assert a fixed length) so it tolerates the variable Dijkstra
   * header: a Leios <b>EB-announcing ranking block</b> appends announcement fields after the
   * standard 10, and {@link PraosHeader#decode} accepts 10- or 12-field Praos/Leios header bodies
   * (rejecting 15-field TPraos headers) — yet the VRF output stays at field 5, so the nonce fold is
   * unaffected. The arm must be a Praos era (Babbage/Conway/Dijkstra); a TPraos arm is a
   * programming error here (use {@link #advanceTrusted(SegwitBlock)} — TPraos carries a separate
   * nonce VRF).
   *
   * @param blockArm the {@code cardanoBlock} union arm (Conway 7, Dijkstra 8)
   * @param slot the header's slot
   * @param prevHashOrEmpty the header's prev-hash, or an empty/null array at the genesis successor
   * @param vrfOutput the certified VRF output (header_body field 5, element 0)
   */
  public void advanceTrustedPraos(
      int blockArm, long slot, byte[] prevHashOrEmpty, byte[] vrfOutput) {
    Era era =
        Era.forBlockArm(blockArm)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "GenesisVrfReplay: unrecognised block arm " + blockArm));
    if (ConsensusProtocol.forEra(era) == ConsensusProtocol.TPRAOS) {
      throw new IllegalStateException(
          "advanceTrustedPraos: " + era + " is TPraos (separate nonce VRF) — use advanceTrusted");
    }
    Optional<byte[]> prevHash =
        (prevHashOrEmpty == null || prevHashOrEmpty.length == 0)
            ? Optional.empty()
            : Optional.of(prevHashOrEmpty);
    tickTo(slot);
    foldContribution(era, slot, prevHash, Nonce.fromVrfOutput(vrfOutput));
  }

  /**
   * An immutable snapshot of the fold's complete mutable state — for a caller that must make the
   * fold <b>reorg-correct</b> (#198): capture before applying a block, {@link #restore} on a
   * rollback to the state as of the rollback point, then re-apply the winning branch. {@link
   * PraosNonces} is immutable, so the record shares it safely.
   */
  public record State(PraosNonces nonces, long currentEpoch, boolean candidateFrozen) {}

  /** Capture the fold's current state (see {@link State}). */
  public State state() {
    return new State(nonces, currentEpoch, candidateFrozen);
  }

  /** Restore a previously captured {@link State} — the rollback half of a reorg (#198). */
  public void restore(State state) {
    this.nonces = state.nonces();
    this.currentEpoch = state.currentEpoch();
    this.candidateFrozen = state.candidateFrozen();
  }

  /**
   * Advance the maintained nonce across the epoch boundary before {@code slot}, if any — the new
   * epoch nonce is the previous epoch's frozen {@code candidate ⭒ lastEpochBlock} ({@link
   * PraosNonces#tickEpoch}).
   *
   * <p>CON-13: exactly ONE transition per block, however many epoch numbers the slot jumps —
   * upstream {@code tickChainDepState} (ouroboros-consensus {@code Protocol/Praos.hs}) ticks on the
   * boolean {@code isNewEpoch} transition, not once per skipped epoch number. Iterating {@code
   * tickEpoch()} per skipped epoch diverges whenever an entire epoch contains zero blocks: on the
   * second iteration {@code lastEpochBlock} is already the ticked {@code lab}, so the {@code
   * evolving/epoch} nonces are computed from the wrong preimage and the node permanently splits
   * from {@code cardano-node} after the empty epoch. A single arrival-side transition is identical
   * for every chain without a multi-epoch empty gap (all real traffic).
   */
  private void tickTo(long slot) {
    long epoch = epochs.epochOf(slot);
    if (currentEpoch < epoch) {
      nonces = nonces.tickEpoch();
      currentEpoch = epoch;
      candidateFrozen = false; // #137: the new epoch's candidate resumes evolving from here
    }
  }

  /**
   * Fold one block's contribution into the evolving/candidate nonce, freezing the candidate with
   * the era's randomness-stabilisation window (erratum 17.3): Shelley..Babbage use the 3k/f TPraos
   * + Babbage window, Conway onward the 4k/f window. The {@code lab} nonce is the block's prev-hash
   * cast directly to a nonce (neutral at the genesis successor) — ouroboros-consensus {@code
   * reupdateChainDepState}.
   */
  private void foldContribution(Era era, long slot, Optional<byte[]> prevHash, Nonce contribution) {
    long epoch = epochs.epochOf(slot);
    long window =
        switch (era) {
          case BYRON, SHELLEY, ALLEGRA, MARY, ALONZO, BABBAGE -> tpraosBabbageWindow;
          case CONWAY, DIJKSTRA -> conwayWindow;
        };
    Nonce lab = prevHash.map(Nonce::new).orElse(Nonce.NEUTRAL);
    long firstSlotNextEpoch = epochs.firstSlotOf(epoch + 1);
    // #137: mirror PraosNonces.applyContribution's freeze test — a block at/after the stability
    // boundary freezes the candidate that seeds the next epoch, making nextEpochNonce() final.
    if (slot + window >= firstSlotNextEpoch) {
      candidateFrozen = true;
    }
    nonces = nonces.applyContribution(contribution, lab, slot, firstSlotNextEpoch, window);
  }
}
