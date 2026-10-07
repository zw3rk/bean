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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Writes the <b>multi-peer</b> Praos nonce handoff for the TURBO snapshot-residue catch-up
 * (lode/plan/turbo-snapshot-residue.md, risk 2). After turbo has advanced the {@link ChainDb} over
 * the settled residue {@code [S, T−k]}, this folds those settled headers forward from the snapshot
 * seed through the <em>same</em> {@link PeerHeaderValidator} engine the multi-peer follow
 * validators use — so the evolved η is byte-identical to a serial follow to T−k — and persists a
 * {@link PraosNonceCheckpoint} at the handoff tip. On the next {@code --peers} boot {@code
 * FullNodeMain} reads exactly that sidecar ({@link PraosNonceCheckpoint#readFrom}) and seeds every
 * {@link PeerHeaderValidator} / {@link LiveEpochNonce} at T−k, so the producer's leader election
 * resumes with the correct η — no snapshot re-derivation, no forging on a stale-epoch nonce.
 *
 * <p>It reads the on-disk chain from the seed each call (never a running fold coupled to the store
 * apply), so it is crash-robust: a turbo run interrupted mid-span and resumed leaves a contiguous
 * {@code [S, tip]} in the ChainDb, and this re-folds the whole of it regardless of where the crash
 * fell.
 *
 * <p><b>Refuse rather than mis-seed.</b> If the settled fold cannot reach the exact handoff tip (a
 * seed gap — a stale db under a swapped-in snapshot — or a mid-chain continuity break), it writes
 * <em>nothing</em> and returns empty: a checkpoint is only ever persisted at the handoff point with
 * the correct η. The resume then falls back to the snapshot seed (safe re-derivation over the
 * contiguous chain) or a prior checkpoint. The write itself is atomic (temp + {@code ATOMIC_MOVE},
 * via {@link PraosNonceCheckpoint#writeTo}) and durability-self-verified: a torn write (crash mid
 * rename on a platform that does not honour atomicity) reads back absent/mismatched and is raised
 * as a hard error rather than left to silently re-seed a wrong η on the next boot.
 *
 * <p>This must NEVER reintroduce the #198 η-corruption class (lode/reports/2026-07-18-…): it folds
 * only forward over settled, never-rolled-back history — there is no rollback path and no reorg —
 * so the double-fold / dropped-block vector that report describes cannot occur here.
 */
public final class TurboResidueNonceCheckpoint {

  private static final System.Logger LOG =
      System.getLogger(TurboResidueNonceCheckpoint.class.getName());

  private TurboResidueNonceCheckpoint() {}

  /**
   * No-op crypto: the fold only evolves η/epoch/opcert over already-settled headers via {@link
   * PeerHeaderValidator#fastForwardThrough}, which never validates — so no real KES/VRF is needed
   * (identical to {@link SettledNonceCheckpointer}'s fold engine).
   */
  private static final PeerHeaderValidator.HeaderCrypto NO_CRYPTO =
      (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true;

  /**
   * Fold the settled residue {@code (seed, chainDb.tip()]} and persist a {@link
   * PraosNonceCheckpoint} at the turbo handoff tip. Returns the written checkpoint, or {@link
   * Optional#empty()} when nothing settled past the seed or the fold cannot reach the handoff tip
   * (a gap — nothing is written).
   *
   * @param chainDb the live block store turbo has advanced to T−k (its tip IS the handoff point)
   * @param seedNonces the Praos nonce tuple at the seed point (the snapshot's, or a prior
   *     checkpoint)
   * @param seedEpoch the epoch in force at the seed point
   * @param seedOcert the per-issuer op-cert counters in force at the seed point
   * @param seedPointHash the seed point's header hash (the snapshot base — unstored — or a
   *     checkpoint tip); the first settled block must link onto it
   * @param seedBlockNo the seed point's block number, or {@link Long#MIN_VALUE} for the unstored
   *     snapshot base (so the first settled block, at any number, is folded)
   * @param epochs the network epoch schedule
   * @param stabilityWindow the randomness-stabilisation window (slots)
   * @param checkpointFile the sidecar path ({@link PraosNonceCheckpoint#defaultPath})
   * @throws IllegalStateException if the checkpoint fails its post-write durability read-back
   */
  public static Optional<PraosNonceCheckpoint> writeAtHandoff(
      ChainDb chainDb,
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      byte[] seedPointHash,
      long seedBlockNo,
      EpochSchedule epochs,
      long stabilityWindow,
      Path checkpointFile) {
    return writeAtHandoff(
        chainDb,
        seedNonces,
        seedEpoch,
        seedOcert,
        seedPointHash,
        seedBlockNo,
        epochs,
        stabilityWindow,
        checkpointFile,
        folded -> true);
  }

  /**
   * As above, and nothing is written unless {@code confirm} accepts the folded checkpoint. The
   * settled catch-up stage passes a comparison with the state of its validating validator (the one
   * that verified every header with real crypto): the two folds must agree on η, the epoch and the
   * op-cert counters, else a checkpoint that differs from the validated state would seed the
   * follower.
   */
  public static Optional<PraosNonceCheckpoint> writeAtHandoff(
      ChainDb chainDb,
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      byte[] seedPointHash,
      long seedBlockNo,
      EpochSchedule epochs,
      long stabilityWindow,
      Path checkpointFile,
      java.util.function.Predicate<PraosNonceCheckpoint> confirm) {
    Optional<StoredBlock> tipOpt = chainDb.tip();
    if (tipOpt.isEmpty()) {
      return Optional.empty(); // nothing stored — the follower catches up the whole gap serially
    }
    StoredBlock tip = tipOpt.get();
    if (seedBlockNo != Long.MIN_VALUE && tip.blockNo() <= seedBlockNo) {
      return Optional.empty(); // nothing new settled past the seed — no fresh checkpoint to write
    }

    // The fold engine — seeded exactly as the multi-peer follow validators are, so its η is the
    // same
    // by construction. NO_CRYPTO + fastForwardThrough evolve η/epoch/opcert without validating.
    PeerHeaderValidator folder =
        new PeerHeaderValidator(
            seedNonces,
            seedEpoch,
            seedOcert,
            Long.MIN_VALUE, // no static-stake leadership — the fold never calls crypto
            Map.of(),
            epochs,
            stabilityWindow,
            NO_CRYPTO,
            1);

    // Walk the on-disk chain from the seed's successor to the handoff tip, folding each Praos
    // header.
    // When the seed is the unstored snapshot base, get() is empty and we start at the store's
    // earliest block, guarding it descends from the seed (else a gap — see class doc).
    byte[] cursorHash = seedPointHash.clone();
    long cursorSlot = tip.slotNo(); // overwritten on the first fold; only cursorHash matters until
    long cursorBlockNo = seedBlockNo;
    boolean cursorStored = chainDb.get(cursorHash).isPresent();
    Optional<StoredBlock> cur = cursorStored ? chainDb.next(cursorHash) : chainDb.next(null);
    while (cur.isPresent() && cur.get().blockNo() <= tip.blockNo()) {
      StoredBlock b = cur.get();
      BlockHeader h = BlockHeader.decode(b.header());
      // Contiguity: every folded block must chain from the cursor. A mismatch is a seed gap (at the
      // first block) or a mid-chain break — either way the fold cannot reach the handoff.
      if (!Arrays.equals(h.prevHash(), cursorHash)) {
        break;
      }
      if (h.isParsed()) { // Conway + Dijkstra fold into η/σ state; skip only pre-Conway arms
        folder.fastForwardThrough(List.of(h));
      }
      cursorHash = b.hash();
      cursorSlot = b.slotNo();
      cursorBlockNo = b.blockNo();
      cur = chainDb.next(b.hash());
    }

    if (!Arrays.equals(cursorHash, tip.hash())) {
      // The fold did not reach the handoff tip — REFUSE. A checkpoint is only ever written at the
      // handoff point with the correct η; a short/wrong η is never persisted (the follower falls
      // back to the snapshot seed over the contiguous chain, or a prior checkpoint).
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[turbo-residue] REFUSING the multi-peer nonce checkpoint: the settled fold reached"
                  + " slot %d (block %d), not the handoff tip slot %d (block %d) — writing nothing,"
                  + " the follower re-derives η from the snapshot.",
              cursorSlot, cursorBlockNo, tip.slotNo(), tip.blockNo()));
      return Optional.empty();
    }

    PraosNonceCheckpoint checkpoint =
        new PraosNonceCheckpoint(
            tip.slotNo(),
            tip.hash(),
            folder.currentEpoch(),
            folder.praosNonces(),
            folder.opcertCountersSnapshot());
    if (!confirm.test(checkpoint)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[turbo-residue] REFUSING the multi-peer nonce checkpoint at slot %d: it differs from"
                  + " the state of the validating validator — writing nothing, the follower"
                  + " re-derives η from the snapshot.",
              tip.slotNo()));
      return Optional.empty();
    }
    checkpoint.writeTo(checkpointFile); // atomic temp + ATOMIC_MOVE

    // Durability self-verify: re-read and confirm the checkpoint landed at the handoff. A torn
    // write
    // reads back absent/mismatched — a hard error, so the next boot never silently re-seeds a wrong
    // η from a partial sidecar.
    Optional<PraosNonceCheckpoint> readback = PraosNonceCheckpoint.readFrom(checkpointFile);
    if (readback.isEmpty()
        || readback.get().slot() != tip.slotNo()
        || !Arrays.equals(readback.get().hash(), tip.hash())) {
      throw new IllegalStateException(
          "[turbo-residue] the multi-peer nonce checkpoint at slot "
              + tip.slotNo()
              + " failed its durability read-back (torn write) — refusing the turbo handoff"
              + " result");
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "[turbo-residue] wrote the multi-peer nonce checkpoint at the handoff tip slot %d"
                + " (epoch %d) — a --peers boot seeds every per-peer validator here, no snapshot"
                + " re-derivation",
            checkpoint.slot(), checkpoint.epoch()));
    return Optional.of(checkpoint);
  }
}
