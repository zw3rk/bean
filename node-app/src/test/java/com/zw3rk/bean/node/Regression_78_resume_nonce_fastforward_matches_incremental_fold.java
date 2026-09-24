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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>#78</b> — the resume-time Praos nonce fast-forward that re-derived a
 * <em>wrong</em> epoch nonce η and VRF-false-rejected the canonical next block, wedging the whole
 * follow (a real multi-hour production outage on a Preview producer).
 *
 * <p><b>Root cause (verified from the wedged db).</b> On resume, each per-peer {@link
 * PeerHeaderValidator} seeds at the bootstrap snapshot's {@link PraosNonces} and re-derives η by
 * {@linkplain PeerHeaderValidator#fastForwardThrough fast-forwarding} the on-disk header chain from
 * that seed. That is only correct when the retained chain is <em>contiguous</em> with the snapshot.
 * In the outage the chain store's <em>earliest</em> retained block sat ~10 epochs <em>above</em>
 * the snapshot (a stale db vs a swapped-in older snapshot). The fast-forward silently
 * <em>skipped</em> the gap's blocks — {@code tickTo} advanced the epoch counter across the
 * boundaries but folded none of the gap's VRF contributions — so the evolving/candidate nonce, and
 * hence η, was wrong for every epoch after the gap. The header crypto then failed VRF (input =
 * {@code Blake2b256(slot ‖ η)}) on the canonical tip.
 *
 * <p><b>Fix (checkpoint, not fold-parity).</b> Fold parity already holds — {@code
 * fastForwardThrough} and the incremental {@code verify} fold identically over the <em>same</em>
 * headers; the divergence is the input <em>range</em> (the fold started above the seed). You cannot
 * re-fold blocks the store no longer holds, so a fold-only fix is impossible. Instead the settled η
 * is checkpointed ({@link PraosNonceCheckpoint}) and a resume seeds the validators at the
 * checkpoint's actual state — no snapshot re-derivation, no dependence on the store reaching back
 * to the snapshot.
 *
 * <p>This reproduces the mechanism deterministically (no node/db): fold a linked chain across three
 * epoch boundaries; a resume seeded from a mid-chain checkpoint (the fix) reproduces the exact η
 * the contiguous fold produced, whereas a resume seeded from the snapshot over the <em>gapped</em>
 * tail (the bug) does not.
 */
final class Regression_78_resume_nonce_fastforward_matches_incremental_fold {

  private static final byte[] ISSUER = filled(28, 0xA1);
  // Epoch length 10, randomness-stability window 2 ⇒ boundaries at slots 10/20/30, candidate
  // freezes
  // at slot ≥ 8 of each epoch — small numbers so the fold is hand-followable.
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The bootstrap-snapshot seed state (distinct non-neutral nonces, like a real PraosState). */
  private static PraosNonces snapshotSeed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)), // epoch
        new Nonce(filled(32, 0x02)), // evolving
        new Nonce(filled(32, 0x03)), // candidate
        new Nonce(filled(32, 0x04)), // lab
        new Nonce(filled(32, 0x05))); // lastEpochBlock
  }

  /**
   * A validator seeded at an arbitrary Praos state (accept-all crypto: we exercise the fold only).
   */
  private static PeerHeaderValidator validatorSeededAt(
      PraosNonces nonces, long epoch, Map<String, Long> ocert) {
    return new PeerHeaderValidator(
        nonces,
        epoch,
        ocert,
        -1L, // snapshotEpoch: no static-stake leadership gate
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
        2160);
  }

  private static BlockHeader headerWithPrev(long slot, int vrfFill, byte[] prevHash) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the validator)
        slot,
        prevHash,
        ISSUER,
        filled(64, vrfFill), // a per-block-distinct VRF output
        1L,
        filled(32, 0x44),
        0L, // opcert counter
        9L,
        0L,
        new byte[] {(byte) vrfFill, (byte) slot}); // rawHeader (opaque to the fold)
  }

  /**
   * A linked chain across three boundaries: each block's prev-hash is the previous block's hash.
   */
  private static List<BlockHeader> linkedChain() {
    int[][] plan = {
      {5, 0x20}, {7, 0x21}, {8, 0x22}, // epoch 0
      {15, 0x23}, {17, 0x24}, {18, 0x25}, // epoch 1
      {25, 0x26}, {27, 0x27}, {28, 0x28}, // epoch 2
      {35, 0x29} // epoch 3
    };
    List<BlockHeader> chain = new ArrayList<>();
    byte[] prev = filled(32, 0x66); // a non-empty prev for the first block
    for (int[] p : plan) {
      BlockHeader h = headerWithPrev(p[0], p[1], prev);
      chain.add(h);
      prev = h.headerHash();
    }
    return chain;
  }

  /**
   * The index of the last block in epoch 1 (slot 18) — the mid-chain "settled" checkpoint point.
   */
  private static final int MID = 5; // chain.get(5) == slot 18

  @Test
  void resumeFromNonceCheckpointReproducesTheContiguousFold_gappedSnapshotResumeDoesNot(
      @TempDir Path tmp) {
    List<BlockHeader> chain = linkedChain();

    // (0) Reference: one validator folds the WHOLE contiguous chain from the snapshot — the η a
    // healthy incremental follow arrives at.
    PeerHeaderValidator reference = validatorSeededAt(snapshotSeed(), 0L, new HashMap<>());
    reference.fastForwardThrough(chain);
    byte[] correctEta = reference.epochNonce();
    long correctEpoch = reference.currentEpoch();

    // (1) Capture the checkpoint at the mid settled point (state after folding chain[0..MID]).
    PeerHeaderValidator upToMid = validatorSeededAt(snapshotSeed(), 0L, new HashMap<>());
    upToMid.fastForwardThrough(chain.subList(0, MID + 1));
    PraosNonceCheckpoint checkpoint =
        new PraosNonceCheckpoint(
            chain.get(MID).slot(),
            chain.get(MID).headerHash(),
            upToMid.currentEpoch(),
            upToMid.praosNonces(),
            upToMid.opcertCountersSnapshot());

    // (2) Persistence round-trips byte-for-byte (written on settle, read on resume).
    Path file = tmp.resolve("praos-nonce");
    checkpoint.writeTo(file);
    PraosNonceCheckpoint loaded =
        PraosNonceCheckpoint.readFrom(file)
            .orElseThrow(() -> new AssertionError("checkpoint absent"));
    assertEquals(checkpoint.slot(), loaded.slot());
    assertArrayEquals(checkpoint.hash(), loaded.hash());
    assertEquals(checkpoint.epoch(), loaded.epoch());
    assertEquals(checkpoint.nonces(), loaded.nonces());
    assertEquals(checkpoint.opcertCounters(), loaded.opcertCounters());

    // (3) THE FIX: resume seeded from the checkpoint, folding only the post-gap tail
    // chain[MID+1..].
    PeerHeaderValidator resumedFromCheckpoint =
        validatorSeededAt(loaded.nonces(), loaded.epoch(), loaded.opcertCounters());
    resumedFromCheckpoint.fastForwardThrough(chain.subList(MID + 1, chain.size()));
    assertArrayEquals(
        correctEta,
        resumedFromCheckpoint.epochNonce(),
        "a resume seeded from the settled nonce checkpoint reproduces the contiguous fold's η");
    assertEquals(correctEpoch, resumedFromCheckpoint.currentEpoch());

    // (4) THE BUG (reproduced): resume seeded from the SNAPSHOT over the same gapped tail — as the
    // production fast-forward did when the store did not reach back to the snapshot — evolves a
    // DIFFERENT η (the gap's blocks were skipped), which is what VRF-false-rejected the canonical
    // tip and wedged the follow.
    PeerHeaderValidator resumedFromSnapshotOverGap =
        validatorSeededAt(snapshotSeed(), 0L, new HashMap<>());
    resumedFromSnapshotOverGap.fastForwardThrough(chain.subList(MID + 1, chain.size()));
    assertFalse(
        Arrays.equals(correctEta, resumedFromSnapshotOverGap.epochNonce()),
        "seeding from the snapshot over the gap skips the gap's blocks → wrong η (the #78 wedge)");
  }

  @Test
  void positive_afterCheckpointResumeAValidHeaderVerifiesWithTheCorrectEta(@TempDir Path tmp) {
    List<BlockHeader> chain = linkedChain();

    // The η a contiguous follow presents to crypto for chain[MID+1] (its epoch's nonce).
    RecordingCrypto refCrypto = new RecordingCrypto(true);
    PeerHeaderValidator contiguous = validatorWith(snapshotSeed(), 0L, refCrypto);
    for (BlockHeader h : chain.subList(0, MID + 2)) { // fold through chain[MID+1] via verify
      assertTrue(contiguous.verify(h));
    }
    byte[] contiguousEtaAtNext = refCrypto.noncesSeen.get(refCrypto.noncesSeen.size() - 1);

    // Resume from the checkpoint captured at MID, then verify chain[MID+1]: the η handed to crypto
    // must equal the contiguous one — and, with a valid (accept-all) crypto, the header is
    // admitted.
    PeerHeaderValidator upToMid = validatorSeededAt(snapshotSeed(), 0L, new HashMap<>());
    upToMid.fastForwardThrough(chain.subList(0, MID + 1));
    PraosNonceCheckpoint checkpoint =
        new PraosNonceCheckpoint(
            chain.get(MID).slot(),
            chain.get(MID).headerHash(),
            upToMid.currentEpoch(),
            upToMid.praosNonces(),
            upToMid.opcertCountersSnapshot());
    Path file = tmp.resolve("praos-nonce");
    checkpoint.writeTo(file);
    PraosNonceCheckpoint loaded = PraosNonceCheckpoint.readFrom(file).orElseThrow();

    RecordingCrypto resumeCrypto = new RecordingCrypto(true);
    PeerHeaderValidator resumed = validatorWith(loaded.nonces(), loaded.epoch(), resumeCrypto);
    assertTrue(
        resumed.verify(chain.get(MID + 1)),
        "a valid canonical header at the resumed epoch is admitted");
    assertArrayEquals(
        contiguousEtaAtNext,
        resumeCrypto.noncesSeen.get(0),
        "the resumed validator hands crypto the SAME (correct) epoch nonce as a contiguous fold");
  }

  @Test
  void negative_afterCheckpointResumeAGenuinelyBadHeaderIsStillRejected(@TempDir Path tmp) {
    List<BlockHeader> chain = linkedChain();
    PeerHeaderValidator upToMid = validatorSeededAt(snapshotSeed(), 0L, new HashMap<>());
    upToMid.fastForwardThrough(chain.subList(0, MID + 1));
    PraosNonceCheckpoint checkpoint =
        new PraosNonceCheckpoint(
            chain.get(MID).slot(),
            chain.get(MID).headerHash(),
            upToMid.currentEpoch(),
            upToMid.praosNonces(),
            upToMid.opcertCountersSnapshot());
    Path file = tmp.resolve("praos-nonce");
    checkpoint.writeTo(file);
    PraosNonceCheckpoint loaded = PraosNonceCheckpoint.readFrom(file).orElseThrow();

    // The fix must not weaken VRF: with a crypto chain that REJECTS (a genuinely bad VRF/nonce),
    // the
    // resumed validator still rejects and leaves its nonce state untouched.
    PeerHeaderValidator resumed =
        validatorWith(loaded.nonces(), loaded.epoch(), new RecordingCrypto(false));
    byte[] before = resumed.epochNonce();
    assertFalse(
        resumed.verify(chain.get(MID + 1)), "a header failing the crypto chain is still rejected");
    assertArrayEquals(before, resumed.epochNonce(), "a rejected header does not advance the nonce");
  }

  private static PeerHeaderValidator validatorWith(
      PraosNonces nonces, long epoch, PeerHeaderValidator.HeaderCrypto crypto) {
    return new PeerHeaderValidator(
        nonces,
        epoch,
        new HashMap<>(),
        -1L,
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        crypto,
        2160);
  }

  /** A crypto stub that records the epoch nonce it is handed and accepts/rejects by flag. */
  private static final class RecordingCrypto implements PeerHeaderValidator.HeaderCrypto {
    private final boolean accept;
    final List<byte[]> noncesSeen = new ArrayList<>();

    RecordingCrypto(boolean accept) {
      this.accept = accept;
    }

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      noncesSeen.add(epochNonce.clone());
      return accept;
    }
  }
}
